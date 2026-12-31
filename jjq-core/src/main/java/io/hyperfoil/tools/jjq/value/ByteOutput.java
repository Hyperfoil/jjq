package io.hyperfoil.tools.jjq.value;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * Growable byte buffer for direct UTF-8 JSON serialization.
 * Used by {@link JqValue#appendToBytes(ByteOutput)} to serialize JSON
 * directly to bytes without intermediate String/StringBuilder allocation.
 *
 * <p>Public so generated mapping classes can emit JSON bytes directly.
 * Obtain an instance via {@link JqValues#acquireByteBuffer()} and release it
 * with {@link JqValues#releaseByteBuffer(ByteOutput)} or
 * {@link JqValues#writeByteBuffer(ByteOutput, java.io.OutputStream)}.</p>
 */
public final class ByteOutput {

    private static final byte[] EMPTY_BYTES = new byte[0];

    /** VarHandle for writing a 2-byte ASCII digit pair into {@code buf} in a single store. */
    private static final VarHandle SHORT_NATIVE =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.nativeOrder());

    /** Little-endian views for forward jeaiii integer formatting (issue #357). */
    private static final VarHandle SHORT_LE =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /** Big-endian views for packed constant-key writes (issue #312). */
    private static final VarHandle INT_BE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_BE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    /** True on little-endian architectures (x86_64, aarch64). */
    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    /** True under GraalVM Native Image (both build-time and runtime initialization,
     * issue #359). Standard JDK property check — zero external dependencies.
     * Native Image AOT cannot fold {@link MemorySegment#get} checks inside loops
     * (~45 ns/iter), so native builds use {@link #scanCleanAsciiSwarChars} and
     * skip {@link MemorySegment#ofArray} allocation while JVMs keep the FFM path.
     */
    private static final boolean IS_NATIVE_IMAGE =
            System.getProperty("org.graalvm.nativeimage.imagecode") != null;

    /** Native-order 64-bit load layout for the pure-core char[] clean-ASCII SWAR scan. */
    private static final ValueLayout.OfLong LONG_NATIVE = IS_NATIVE_IMAGE
            ? null
            : ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.nativeOrder());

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
    private static final int CLEAN_SWAR_MIN = 32;

    /** Two-digit ASCII pairs {@code "00".."99"} packed in native byte order for single-store emission. */
    private static final short[] LONG_DIGIT_PAIRS = new short[100];
    /** Little-endian two-digit ASCII pairs {@code "00".."99"} (positive shorts in 0x3030..0x3939) for jeaiii. */
    private static final short[] DIGIT_PAIRS_LE = new short[100];
    /** Little-endian lowercase hex pairs {@code "00".."1f"} for single-store control-char escaping (issue #358). */
    private static final short[] CTRL_HEX_PAIRS_LE = new short[32];
    /**
     * Little-endian 2-byte escape pairs indexed by {@code c & 0x7F}; zero marks
     * control chars emitted as 6-byte unicode escapes via {@link #CTRL_HEX_PAIRS_LE}.
     * Padded to 128 entries so {@code ESCAPE_PAIRS_LE[c & 0x7F]} has no bounds check.
     */
    private static final short[] ESCAPE_PAIRS_LE = new short[128];
    static {
        boolean le = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        for (int i = 0; i < 100; i++) {
            int d0 = '0' + (i / 10);
            int d1 = '0' + (i % 10);
            short lePair = (short) (d0 | (d1 << 8));
            DIGIT_PAIRS_LE[i] = lePair;
            LONG_DIGIT_PAIRS[i] = le ? lePair : (short) ((d0 << 8) | d1);
        }
        for (int i = 0; i < 32; i++) {
            int hi = '0' + (i >>> 4);
            int lo = i & 0xF;
            int loChar = lo < 10 ? ('0' + lo) : ('a' + lo - 10);
            CTRL_HEX_PAIRS_LE[i] = (short) (hi | (loChar << 8));
        }
        ESCAPE_PAIRS_LE['"']  = (short) 0x225C;
        ESCAPE_PAIRS_LE['\\'] = (short) 0x5C5C;
        ESCAPE_PAIRS_LE['\b'] = (short) 0x625C;
        ESCAPE_PAIRS_LE['\f'] = (short) 0x665C;
        ESCAPE_PAIRS_LE['\n'] = (short) 0x6E5C;
        ESCAPE_PAIRS_LE['\r'] = (short) 0x725C;
        ESCAPE_PAIRS_LE['\t'] = (short) 0x745C;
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
    boolean parkOnFirstGrow;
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

    public ByteOutput(int initialCapacity) {
        this.buf = new byte[initialCapacity];
        this.parkOnFirstGrow = false;
    }

    /** Create a ByteOutput backed by the given buffer. Used for pre-sized serialization. */
    public ByteOutput(byte[] buffer) {
        this.buf = buffer;
        this.parkOnFirstGrow = false;
    }

    private ByteOutput(byte[] buffer, boolean parkOnFirstGrow) {
        this.buf = buffer;
        this.parkOnFirstGrow = parkOnFirstGrow;
    }

    /**
     * Create a pre-sized ByteOutput targeting an exact-fit {@link #toByteArray()}
     * return. If the estimate fits exactly, {@code toByteArray()} returns the
     * primary buffer with zero copy. If a slight expansion or speculative write
     * reservation overflows the primary buffer, the first {@link #grow(int)}
     * parks the filled primary buffer and spills the tail into a small secondary
     * buffer instead of doubling 2x and copying twice.
     */
    static ByteOutput forExactSize(int capacity) {
        return new ByteOutput(new byte[capacity], true);
    }

    public void reset() {
        pos = 0;
        if (overflowHead != null) {
            overflowHead = null;
            overflowHeadLen = 0;
        }
        if (hotKeys != null) {
            hotKeys = null;
            hotPrefixes = null;
        }
        if (keyPrefixRing != null) {
            keyPrefixRing = null;
        }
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
     * Swap the backing array for a caller-owned target while keeping the retained
     * {@code charScratch} warm; returns the previous backing array for
     * {@link #restoreBuffer(byte[])}.
     */
    byte[] swapBuffer(byte[] target) {
        byte[] prev = this.buf;
        this.buf = target;
        reset();
        return prev;
    }

    /**
     * Exact-size variant of {@link #swapBuffer(byte[])} that enables
     * {@code parkOnFirstGrow} for the duration of the swapped call so
     * exact-fit {@link JqValues#serializeToBytes} calls return zero-copy and
     * slight overshoots spill without 2x doubling, while reusing {@code charScratch}.
     */
    byte[] swapBufferExact(byte[] target) {
        byte[] prev = this.buf;
        this.buf = target;
        this.parkOnFirstGrow = true;
        reset();
        return prev;
    }

    /** Restore a previously swapped backing array and clear per-call caches. */
    void restoreBuffer(byte[] prev) {
        this.buf = prev;
        this.parkOnFirstGrow = false;
        reset();
    }

    /**
     * Detach an oversized backing array handed off zero-copy to a caller,
     * replacing {@code buf} with a zero-length sentinel so this
     * {@code ByteOutput} (and its warm {@code charScratch})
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

    private KeyPrefixes buildKeyPrefixes(String[] keys, int size) {
        if (size > keys.length) {
            throw new IndexOutOfBoundsException();
        }
        int[] ends = new int[size];
        ByteOutput tmp = new ByteOutput(Math.max(64, size * 16));
        // Reuse this pooled ByteOutput's charScratch/charSegment so a key-cache
        // miss does not allocate and zero a throwaway 16 KB char[8192] per schema.
        tmp.charScratch = this.charScratch;
        tmp.charSegment = this.charSegment;
        if (size > 0) {
            String k0 = keys[0];
            byte[] kb0 = JqValues.internedCommaJsonKeyBytes(k0);
            if (kb0 != null) {
                tmp.writeOpenCommaKey(kb0);
            } else {
                tmp.writeJsonKey(k0, '{');
            }
            ends[0] = tmp.pos;
            for (int i = 1; i < size; i++) {
                String ki = keys[i];
                byte[] kb = JqValues.internedCommaJsonKeyBytes(ki);
                if (kb != null) {
                    tmp.writeKey(kb);
                } else {
                    tmp.writeJsonKey(ki, ',');
                }
                ends[i] = tmp.pos;
            }
        }
        // Guarantee >= 32 readable slack bytes past every key offset for writeKeySlice.
        tmp.ensureCapacity(32);
        if (this.charScratch == null && tmp.charScratch != null) {
            this.charScratch = tmp.charScratch;
            this.charSegment = tmp.charSegment;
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
        int p = pos;
        System.arraycopy(src, off, buf, p, len);
        pos = p + len;
    }

    public void writeBytes(byte[] src) {
        writeBytes(src, 0, src.length);
    }

    /**
     * Fast-path slice copy for {@link KeyPrefixes} (issue #377): copies up to
     * 32 bytes with 1–4 unaligned word stores without {@code System.arraycopy}
     * bounds-check clutter or stub calls, preserving {@code forExactSize} slack.
     */
    void writeKeySlice(byte[] src, int off, int len) {
        byte[] dst = this.buf;
        int p = this.pos;
        if (IS_LITTLE_ENDIAN && len <= 32
                && p >= 0 && p <= dst.length - 32
                && off >= 0 && off <= src.length - 32) {
            LONG_LE.set(dst, p, (long) LONG_LE.get(src, off));
            if (len > 8) {
                LONG_LE.set(dst, p + 8, (long) LONG_LE.get(src, off + 8));
                if (len > 16) {
                    LONG_LE.set(dst, p + 16, (long) LONG_LE.get(src, off + 16));
                    if (len > 24) {
                        LONG_LE.set(dst, p + 24, (long) LONG_LE.get(src, off + 24));
                    }
                }
            }
            this.pos = p + len;
            return;
        }
        writeBytes(src, off, len);
    }

    /**
     * Write {@code {"key":} directly from a cached {@code ,"key":} byte array
     * by copying all bytes and overwriting the leading comma with {@code '{'}.
     */
    void writeOpenCommaKey(byte[] commaKey) {
        int len = commaKey.length;
        ensureCapacity(len);
        int p = pos;
        byte[] dst = buf;
        System.arraycopy(commaKey, 0, dst, p, len);
        dst[p] = '{';
        pos = p + len;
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
     * <code>,</code>.
     */
    public void writeKey(byte[] key) {
        writeBytes(key, 0, key.length);
    }

    /**
     * Write {@code '{'} followed by a precomputed JSON key prefix ({@code "key":})
     * with a single capacity check and one {@code pos} update.
     */
    void writeOpenKey(byte[] key) {
        int len = key.length;
        ensureCapacity(len + 1);
        int p = pos;
        byte[] dst = buf;
        dst[p++] = '{';
        System.arraycopy(key, 0, dst, p, len);
        pos = p + len;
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
     * Write an already-quoted clean JSON key slice ({@code "key"}) followed by
     * {@code ':'}, optionally preceded by {@code ','}, with a single capacity check.
     */
    void writeQuotedKey(byte[] src, int off, int len, boolean comma) {
        ensureCapacity(len + 2);
        int p = pos;
        byte[] dst = buf;
        if (comma) dst[p++] = ',';
        if (len > 0) {
            System.arraycopy(src, off, dst, p, len);
            p += len;
        }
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
        long bits = Double.doubleToRawLongBits(d);
        if ((bits & 0x7FF0_0000_0000_0000L) == 0x7FF0_0000_0000_0000L) {
            writeNull();
            return;
        }
        if (bits == Long.MIN_VALUE) {
            writeTwoBytes('-', '0');
            return;
        }
        long asLong = (long) d;
        if ((double) asLong == d) {
            writeLong(asLong);
            return;
        }
        FloatDecimalBytes.writeJqFractionalOrLargeDouble(this, bits, Math.abs(d));
    }

    /**
     * Write a double using Java's standard decimal spelling ({@link Double#toString(double)},
     * preserving {@code .0} on whole numbers for JSON-B parity) directly into {@code buf}
     * without allocating. Non-finite values render as {@code null}.
     *
     * @param d the double to write
     */
    public void writeJavaDouble(double d) {
        FloatDecimalBytes.writeJavaDouble(this, d);
    }

    /**
     * Write a float using JSON-B's decimal spelling ({@link Float#toString(float)} for
     * {@code 0f} and {@code [1e-3f, 1e7f)}, matching
     * {@code new BigDecimal(Float.toString(f)).toString()} outside that range) directly
     * into {@code buf} without allocating. Non-finite values render as {@code null}.
     *
     * @param f the float to write
     */
    public void writeJavaFloat(float f) {
        FloatDecimalBytes.writeJavaFloat(this, f);
    }

    // --- Int / Long to ASCII digits (modular jeaiii, issue #357) ---

    /**
     * Write a 32-bit signed integer as base-10 ASCII digits directly into this
     * buffer using modular forward {@code jeaiii} fixed-point multiply-shifts
     * (zero divisions and zero digit-count pre-pass on the hot path).
     *
     * <p>When fewer than 11 bytes remain in {@code buf}, delegates to
     * {@link #writeLongExact(long)} so {@link #forExactSize(int)} buffers never
     * spuriously overflow.</p>
     *
     * @param x the integer to write
     */
    public void writeInt(int x) {
        byte[] b = buf;
        int p = pos;
        if (b.length - p < 11) {
            writeLongExact(x);
            return;
        }
        int q0 = x;
        if (x < 0) {
            q0 = -q0;
            SHORT_LE.set(b, p, (short) 0x322D); // "-2"
            p++;
            if (q0 == x) { // Integer.MIN_VALUE
                q0 = 147_483_648;
                p++;
            }
        }
        pos = writePositiveIntModular(q0, p, b, DIGIT_PAIRS_LE);
    }

    /**
     * Write a 64-bit signed integer as base-10 ASCII digits directly into this
     * buffer using modular forward {@code jeaiii} and 8-digit
     * {@link Math#multiplyHigh} chunking (issue #357).
     *
     * <p>When fewer than 20 bytes remain in {@code buf}, delegates to
     * {@link #writeLongExact(long)} so {@link #forExactSize(int)} buffers never
     * spuriously overflow.</p>
     *
     * @param x the long value to write
     */
    public void writeLong(long x) {
        byte[] b = buf;
        int p = pos;
        if (b.length - p < 20) {
            writeLongExact(x);
            return;
        }
        pos = writeLongJeaiii(x, p, b, DIGIT_PAIRS_LE);
    }

    /**
     * Exact-capacity fallback for {@link #writeInt(int)} and {@link #writeLong(long)}
     * when the remaining buffer headroom is tighter than the worst-case digit count
     * (11 / 20 bytes), preserving zero-copy {@link #forExactSize(int)} guarantees.
     */
    private void writeLongExact(long v) {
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
        writePositiveLongAt(b, end, v);
    }

    private static int writeLongJeaiii(long x, int pos, byte[] buf, short[] ds) {
        long q0 = x;
        if (x < 0L) {
            q0 = -q0;
            INT_LE.set(buf, pos, 0x3232392D); // "-922"
            pos++;
            if (q0 == x) { // Long.MIN_VALUE
                q0 = 3_372_036_854_775_808L;
                pos += 3;
            }
        }
        if (q0 < 100_000_000L) {
            return writePositiveIntModular((int) q0, pos, buf, ds);
        }
        long q1 = Math.multiplyHigh(q0, 6189700196426901375L) >>> 25; // q0 / 10^8
        if (q1 < 100_000_000L) {
            pos = writePositiveIntModular((int) q1, pos, buf, ds);
        } else {
            long q2 = Math.multiplyHigh(q0, 8307674973655724206L) >>> 52; // q0 / 10^16
            pos = write1To4Digits((int) q2, pos, buf, ds); // q2 <= 922
            pos = write8Digits(q1 - q2 * 100_000_000L, pos, buf, ds);
        }
        return write8Digits(q0 - q1 * 100_000_000L, pos, buf, ds);
    }

    /**
     * Modular dispatcher for James Anhalt's {@code jeaiii} forward formatting.
     * Kept split into three &lt; 325 B range helpers so every tier stays below
     * HotSpot C2's {@code FreqInlineSize} ceiling and inlines selectively per
     * callsite MDO profile.
     */
    private static int writePositiveIntModular(int q0, int pos, byte[] buf, short[] ds) {
        if (q0 < 10_000) {
            return write1To4Digits(q0, pos, buf, ds);
        }
        if (q0 < 100_000_000) {
            return write5To8Digits(q0, pos, buf, ds);
        }
        return write9To10Digits(q0, pos, buf, ds);
    }

    private static int write1To4Digits(int q0, int pos, byte[] buf, short[] ds) {
        if (q0 < 100) {
            if (q0 < 10) {
                buf[pos] = (byte) (q0 | '0');
                return pos + 1;
            }
            SHORT_LE.set(buf, pos, ds[q0]);
            return pos + 2;
        }
        int q1 = (q0 * 5243) >>> 19; // q0 / 100 (exact for 0..16383)
        int d2 = ds[q0 - q1 * 100] << 8;
        if (q0 < 1000) {
            INT_LE.set(buf, pos, q1 | d2 | '0');
            return pos + 3;
        }
        INT_LE.set(buf, pos, ds[q1] | (d2 << 8));
        return pos + 4;
    }

    private static int write5To8Digits(int q0, int pos, byte[] buf, short[] ds) {
        if (q0 < 1_000_000) {
            long q1 = q0 * 429497L;
            long q2 = (q1 & 0xFFFFFFFFL) * 100L;
            long q3 = (q2 & 0xFFFFFFFFL) * 100L;
            int r1 = (int) (q1 >>> 32);
            long d2 = (long) ds[(int) (q2 >>> 32)] << 8;
            long d3 = (long) ds[(int) (q3 >>> 32)] << 24;
            if (q0 < 100_000) {
                LONG_LE.set(buf, pos, r1 | d2 | d3 | '0');
                return pos + 5;
            }
            LONG_LE.set(buf, pos, ds[r1] | ((d2 | d3) << 8));
            return pos + 6;
        }
        long q1 = q0 * 140737489L;
        long q2 = (q1 & 0x7FFFFFFFFFFFL) * 100L;
        long q3 = (q2 & 0x7FFFFFFFFFFFL) * 100L;
        long q4 = (q3 & 0x7FFFFFFFFFFFL) * 100L;
        int r1 = (int) (q1 >>> 47);
        long d2 = (long) ds[(int) (q2 >>> 47)] << 8;
        long d3 = (long) ds[(int) (q3 >>> 47)] << 24;
        long d4 = (long) ds[(int) (q4 >>> 47)] << 40;
        if (q0 < 10_000_000) {
            LONG_LE.set(buf, pos, r1 | d2 | d3 | d4 | '0');
            return pos + 7;
        }
        LONG_LE.set(buf, pos, ds[r1] | ((d2 | d3 | d4) << 8));
        return pos + 8;
    }

    private static int write9To10Digits(int q0, int pos, byte[] buf, short[] ds) {
        long q1 = q0 * 1441151881L;
        long q2 = (q1 & 0x1FFFFFFFFFFFFFFL) * 100L;
        long q3 = (q2 & 0x1FFFFFFFFFFFFFFL) * 100L;
        long q4 = (q3 & 0x1FFFFFFFFFFFFFFL) * 100L;
        long q5 = (q4 & 0x1FFFFFFFFFFFFFFL) * 100L;
        int r1 = (int) (q1 >>> 57);
        int end;
        if (q0 < 1_000_000_000) {
            SHORT_LE.set(buf, pos, (short) (r1 | '0'));
            end = pos + 9;
        } else {
            SHORT_LE.set(buf, pos, ds[r1]);
            end = pos + 10;
        }
        long d2 = ds[(int) (q2 >>> 57)];
        long d3 = (long) ds[(int) (q3 >>> 57)] << 16;
        long d4 = (long) ds[(int) (q4 >>> 57)] << 32;
        long d5 = (long) ds[(int) (q5 >>> 57)] << 48;
        LONG_LE.set(buf, end - 8, d2 | d3 | d4 | d5);
        return end;
    }

    private static int write8Digits(long x, int pos, byte[] buf, short[] ds) {
        long q1 = x * 140737489L;
        long q2 = (q1 & 0x7FFFFFFFFFFFL) * 100L;
        long q3 = (q2 & 0x7FFFFFFFFFFFL) * 100L;
        long q4 = (q3 & 0x7FFFFFFFFFFFL) * 100L;
        long d1 = ds[(int) (q1 >>> 47)];
        long d2 = (long) ds[(int) (q2 >>> 47)] << 16;
        long d3 = (long) ds[(int) (q3 >>> 47)] << 32;
        long d4 = (long) ds[(int) (q4 >>> 47)] << 48;
        LONG_LE.set(buf, pos, d1 | d2 | d3 | d4);
        return pos + 8;
    }

    /**
     * Write the exact base-10 digits of a positive {@code long} backward ending at {@code end}.
     * Caller guarantees {@code v > 0} and capacity for {@code longDigitCount(v)} bytes.
     */
    private static void writePositiveLongAt(byte[] b, int end, long v) {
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

    // --- BigInteger / BigDecimal direct serialization (issue #351) ---

    private static final BigInteger TEN_18 = BigInteger.valueOf(1_000_000_000_000_000_000L);
    private static final int MAX_POW10_SQUARE_INDEX = 25; // 18 << 25 = 603,979,776 digits

    /** Cached squares {@code 10^(18 * 2^k)} for balanced divide-and-conquer BigInteger emission. */
    private static volatile BigInteger[] pow10Squares = initPow10Squares();

    private static BigInteger[] initPow10Squares() {
        BigInteger[] arr = new BigInteger[5]; // 10^18 .. 10^288 (~250 B total)
        arr[0] = TEN_18;
        for (int i = 1; i < arr.length; i++) {
            arr[i] = arr[i - 1].multiply(arr[i - 1]);
        }
        return arr;
    }

    private static BigInteger pow10Square(int k) {
        BigInteger[] cur = pow10Squares;
        if (k < cur.length) {
            return cur[k];
        }
        return growPow10Squares(k);
    }

    private static synchronized BigInteger growPow10Squares(int k) {
        BigInteger[] cur = pow10Squares;
        if (k < cur.length) {
            return cur[k];
        }
        BigInteger[] next = Arrays.copyOf(cur, k + 1);
        for (int i = cur.length; i <= k; i++) {
            next[i] = next[i - 1].multiply(next[i - 1]);
        }
        pow10Squares = next;
        return next[k];
    }

    /**
     * Write a {@link BigInteger} as exact base-10 JSON digits directly into this
     * buffer without intermediate {@link String} or {@link JqNumber} allocation.
     * Null renders as {@code null}.
     *
     * @param value the integer to write (may be null)
     */
    public void writeBigInteger(BigInteger value) {
        if (value == null) {
            writeNull();
            return;
        }
        if (value.bitLength() < 64) {
            writeLong(value.longValue());
            return;
        }
        if (value.signum() < 0) {
            writeByte('-');
            value = value.negate();
        }
        writePositiveBigInteger(value);
    }

    // --- UUID & java.time.* direct serialization (issue #353) ---

    /**
     * Write a quoted {@link java.util.UUID} directly into this buffer without
     * intermediate {@link String} allocation or escape scanning. Null renders as {@code null}.
     */
    public void writeUuid(java.util.UUID value) {
        TemporalUuidBytes.writeUuid(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.Instant} directly into this buffer,
     * matching {@link java.time.Instant#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeInstant(java.time.Instant value) {
        TemporalUuidBytes.writeInstant(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.LocalDate} directly into this buffer,
     * matching {@link java.time.LocalDate#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeLocalDate(java.time.LocalDate value) {
        TemporalUuidBytes.writeLocalDate(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.LocalTime} directly into this buffer,
     * matching {@link java.time.LocalTime#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeLocalTime(java.time.LocalTime value) {
        TemporalUuidBytes.writeLocalTime(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.LocalDateTime} directly into this buffer,
     * matching {@link java.time.LocalDateTime#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeLocalDateTime(java.time.LocalDateTime value) {
        TemporalUuidBytes.writeLocalDateTime(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.OffsetDateTime} directly into this buffer,
     * matching {@link java.time.OffsetDateTime#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeOffsetDateTime(java.time.OffsetDateTime value) {
        TemporalUuidBytes.writeOffsetDateTime(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.ZonedDateTime} directly into this buffer,
     * matching {@link java.time.ZonedDateTime#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeZonedDateTime(java.time.ZonedDateTime value) {
        TemporalUuidBytes.writeZonedDateTime(this, value);
    }

    /**
     * Write a quoted ISO-8601 {@link java.time.Duration} directly into this buffer,
     * matching {@link java.time.Duration#toString()} byte-for-byte with zero allocation.
     * Null renders as {@code null}.
     */
    public void writeDuration(java.time.Duration value) {
        TemporalUuidBytes.writeDuration(this, value);
    }

    // --- Base64 direct serialization for byte[] and ByteBuffer (issue #354) ---

    /**
     * Write a {@code byte[]} as a quoted RFC 4648 Base64 JSON string directly
     * into this buffer with zero {@link String} allocation and zero escape
     * scanning. Null renders as {@code null}.
     */
    public void writeBase64(byte[] src) {
        if (src == null) {
            writeNull();
            return;
        }
        Base64Bytes.writeBase64(this, src, 0, src.length);
    }

    /**
     * Write {@code src[off..off+len)} as a quoted RFC 4648 Base64 JSON string
     * directly into this buffer with zero {@link String} allocation and zero
     * escape scanning. Null {@code src} renders as {@code null}.
     */
    public void writeBase64(byte[] src, int off, int len) {
        Base64Bytes.writeBase64(this, src, off, len);
    }

    /**
     * Write the remaining bytes of a {@link java.nio.ByteBuffer} as a quoted
     * RFC 4648 Base64 JSON string directly into this buffer without mutating
     * the buffer's position/limit or allocating intermediate arrays or strings.
     * Null renders as {@code null}.
     */
    public void writeBase64(java.nio.ByteBuffer buf) {
        Base64Bytes.writeBase64(this, buf);
    }

    /**
     * Write a {@link BigDecimal} using jq's canonical formatting directly into
     * this buffer without intermediate {@link JqNumber}, {@code stripTrailingZeros()},
     * or {@link String} allocation on the compact path (issue #351).
     *
     * <p>Matches {@link JqNumber#of(BigDecimal)} serialization exactly: any zero
     * renders as {@code 0}; trailing zeros are stripped; stripped scale in
     * {@code [-20, 20]} renders in plain notation; outside {@code [-20, 20]}
     * matches {@link BigDecimal#toString()}.</p>
     *
     * @param value the decimal to write (may be null)
     */
    public void writeBigDecimal(BigDecimal value) {
        if (value == null) {
            writeNull();
            return;
        }
        int sign = value.signum();
        if (sign == 0) {
            writeByte('0');
            return;
        }
        int scale = value.scale();
        int prec = value.precision();
        if (prec <= 18) {
            // Compact BigDecimal: intCompact is guaranteed populated and != INFLATED.
            // scaleByPowerOfTen(scale).longValue() avoids unscaledValue()'s BigInteger
            // allocation and scalar-replaces under C2 escape analysis.
            long unscaled = (scale == 0) ? value.longValue() : value.scaleByPowerOfTen(scale).longValue();
            long abs = sign < 0 ? -unscaled : unscaled;
            writeDecimalLong(sign < 0, abs, prec, scale, true, value);
            return;
        }
        BigInteger unscaled = value.unscaledValue();
        if (unscaled.bitLength() < 64) {
            long u = unscaled.longValue();
            if (u != Long.MIN_VALUE) {
                long abs = sign < 0 ? -u : u;
                writeDecimalLong(sign < 0, abs, prec, scale, true, value);
                return;
            }
        }
        writeDecimalLarge(sign < 0, sign < 0 ? unscaled.negate() : unscaled, scale, true, value);
    }

    /**
     * Write a {@link BigDecimal} preserving its exact scale (matching
     * {@link BigDecimal#toString()} for JSON-B parity) directly into this buffer
     * without intermediate {@link JqNumber} or {@link String} allocation.
     * Null renders as {@code null}.
     *
     * @param value the decimal to write (may be null)
     */
    public void writeJavaBigDecimal(BigDecimal value) {
        if (value == null) {
            writeNull();
            return;
        }
        int sign = value.signum();
        int scale = value.scale();
        if (sign == 0) {
            writeScaledZero(scale);
            return;
        }
        int prec = value.precision();
        if (prec <= 18) {
            long unscaled = (scale == 0) ? value.longValue() : value.scaleByPowerOfTen(scale).longValue();
            long abs = sign < 0 ? -unscaled : unscaled;
            writeDecimalLong(sign < 0, abs, prec, scale, false, value);
            return;
        }
        BigInteger unscaled = value.unscaledValue();
        if (unscaled.bitLength() < 64) {
            long u = unscaled.longValue();
            if (u != Long.MIN_VALUE) {
                long abs = sign < 0 ? -u : u;
                writeDecimalLong(sign < 0, abs, prec, scale, false, value);
                return;
            }
        }
        writeDecimalLarge(sign < 0, sign < 0 ? unscaled.negate() : unscaled, scale, false, value);
    }

    /** Exact {@link BigDecimal#toString()} formatting for zero with arbitrary {@code scale}. */
    private void writeScaledZero(int scale) {
        if (scale == 0) {
            writeByte('0');
            return;
        }
        if (scale > 0 && scale <= 6) {
            int total = 2 + scale;
            ensureCapacity(total);
            int p = pos;
            byte[] b = buf;
            pos = p + total;
            b[p] = '0';
            b[p + 1] = '.';
            for (int i = 0; i < scale; i++) {
                b[p + 2 + i] = '0';
            }
            return;
        }
        // Scientific zero: "0E+" / "0E-" + |-(long) scale|
        long adj = -(long) scale;
        long absExp = adj < 0 ? -adj : adj;
        int expDigits = longDigitCount(absExp);
        int total = 3 + expDigits;
        ensureCapacity(total);
        int p = pos;
        byte[] b = buf;
        pos = p + total;
        Objects.checkFromIndexSize(p, total, b.length);
        b[p] = '0';
        b[p + 1] = 'E';
        b[p + 2] = (byte) (adj >= 0 ? '+' : '-');
        writePositiveLongAt(b, p + total, absExp);
    }

    /**
     * Format a non-zero decimal whose magnitude fits in a positive {@code long}
     * ({@code 1 <= abs <= Long.MAX_VALUE}) directly into {@code buf}.
     */
    private void writeDecimalLong(boolean neg, long abs, int prec, long scale,
                                  boolean jqMode, BigDecimal original) {
        if (jqMode) {
            long q = abs / 10;
            if (abs == q * 10) {
                abs = q;
                scale--;
                prec--;
                while (abs >= 100) {
                    long q100 = abs / 100;
                    if (abs != q100 * 100) {
                        break;
                    }
                    abs = q100;
                    scale -= 2;
                    prec -= 2;
                }
                q = abs / 10;
                if (abs == q * 10) {
                    abs = q;
                    scale--;
                    prec--;
                }
                if (scale < Integer.MIN_VALUE) {
                    // Match BigDecimal.stripTrailingZeros() scale underflow exception
                    original.stripTrailingZeros();
                }
            }
        }
        long adj = -scale + (prec - 1);
        if (jqMode ? (scale <= 0 && scale >= -20) : (scale == 0)) {
            int tz = (int) (-scale);
            int total = (neg ? 1 : 0) + prec + tz;
            ensureCapacity(total);
            int p = pos;
            byte[] b = buf;
            pos = p + total;
            Objects.checkFromIndexSize(p, total, b.length);
            if (neg) {
                b[p++] = '-';
            }
            writePositiveLongAt(b, p + prec, abs);
            if (tz > 0) {
                int zStart = p + prec;
                for (int i = 0; i < tz; i++) {
                    b[zStart + i] = '0';
                }
            }
            return;
        }
        if (scale > 0 && (adj >= -6 || (jqMode && scale <= 20))) {
            int s = (int) scale;
            if (s < prec) {
                int intDigits = prec - s;
                int total = (neg ? 1 : 0) + prec + 1;
                ensureCapacity(total);
                int p = pos;
                byte[] b = buf;
                pos = p + total;
                Objects.checkFromIndexSize(p, total, b.length);
                if (neg) {
                    b[p++] = '-';
                }
                writePositiveLongAt(b, p + 1 + prec, abs);
                for (int i = 0; i < intDigits; i++) {
                    b[p + i] = b[p + i + 1];
                }
                b[p + intDigits] = '.';
            } else {
                int leadingZeros = s - prec;
                int total = (neg ? 1 : 0) + 2 + leadingZeros + prec;
                ensureCapacity(total);
                int p = pos;
                byte[] b = buf;
                pos = p + total;
                Objects.checkFromIndexSize(p, total, b.length);
                if (neg) {
                    b[p++] = '-';
                }
                b[p++] = '0';
                b[p++] = '.';
                for (int i = 0; i < leadingZeros; i++) {
                    b[p++] = '0';
                }
                writePositiveLongAt(b, p + prec, abs);
            }
            return;
        }
        // Scientific notation: optional '-', first digit, optional '.' + remaining digits, 'E', sign, exp
        long absExp = adj < 0 ? -adj : adj;
        int expDigits = absExp == 0 ? 1 : longDigitCount(absExp);
        int total = (neg ? 1 : 0) + prec + (prec > 1 ? 1 : 0) + 2 + expDigits;
        ensureCapacity(total);
        int p = pos;
        byte[] b = buf;
        pos = p + total;
        Objects.checkFromIndexSize(p, total, b.length);
        if (neg) {
            b[p++] = '-';
        }
        if (prec == 1) {
            b[p++] = (byte) ('0' + abs);
        } else {
            writePositiveLongAt(b, p + 1 + prec, abs);
            b[p] = b[p + 1];
            b[p + 1] = '.';
            p += prec + 1;
        }
        b[p++] = 'E';
        b[p++] = (byte) (adj >= 0 ? '+' : '-');
        if (absExp == 0) {
            b[p] = '0';
        } else {
            writePositiveLongAt(b, p + expDigits, absExp);
        }
    }

    /**
     * Format a non-zero decimal whose magnitude exceeds {@link Long#MAX_VALUE}
     * directly into {@code buf} without creating an intermediate {@link String}.
     */
    private void writeDecimalLarge(boolean neg, BigInteger abs, long scale,
                                   boolean jqMode, BigDecimal original) {
        // Reserve maxDigits + 32 up front so buf never grows mid-number (safe under parkOnFirstGrow).
        int maxDigits = (int) (((long) abs.bitLength() * 30103L) / 100000L) + 2;
        ensureCapacity(maxDigits + 32);
        if (neg) {
            buf[pos++] = '-';
        }
        int digitStart = pos;
        writePositiveBigInteger(abs);
        int digitEnd = pos;
        byte[] b = buf;
        if (jqMode) {
            while (digitEnd > digitStart && b[digitEnd - 1] == '0') {
                digitEnd--;
                scale--;
            }
            if (scale < Integer.MIN_VALUE) {
                pos = neg ? digitStart - 1 : digitStart;
                original.stripTrailingZeros();
            }
        }
        int p = digitEnd - digitStart;
        long adj = -scale + (p - 1);
        if (jqMode ? (scale <= 0 && scale >= -20) : (scale == 0)) {
            int tz = (int) (-scale);
            if (tz > 0) {
                Arrays.fill(b, digitEnd, digitEnd + tz, (byte) '0');
            }
            pos = digitEnd + tz;
            return;
        }
        if (scale > 0 && (adj >= -6 || (jqMode && scale <= 20))) {
            int s = (int) scale;
            if (s < p) {
                int intDigits = p - s;
                System.arraycopy(b, digitStart + intDigits, b, digitStart + intDigits + 1, s);
                b[digitStart + intDigits] = '.';
                pos = digitEnd + 1;
            } else {
                int prefix = 2 + (s - p);
                System.arraycopy(b, digitStart, b, digitStart + prefix, p);
                b[digitStart] = '0';
                b[digitStart + 1] = '.';
                Arrays.fill(b, digitStart + 2, digitStart + prefix, (byte) '0');
                pos = digitStart + prefix + p;
            }
            return;
        }
        if (p > 1) {
            System.arraycopy(b, digitStart + 1, b, digitStart + 2, p - 1);
            b[digitStart + 1] = '.';
            digitEnd++;
        }
        int cur = digitEnd;
        b[cur++] = 'E';
        b[cur++] = (byte) (adj >= 0 ? '+' : '-');
        long absExp = adj < 0 ? -adj : adj;
        if (absExp == 0) {
            b[cur++] = '0';
        } else {
            int expDigits = longDigitCount(absExp);
            writePositiveLongAt(b, cur + expDigits, absExp);
            cur += expDigits;
        }
        pos = cur;
    }

    /** {@code 5^18}: exact odd factor of {@code 10^18 = 2^18 * 5^18} for 120-bit division without {@code BigInteger}. */
    private static final long FIVE_18 = 3_814_697_265_625L;

    /** Emit positive {@code v} ({@code v >= 0}) in base 10 via balanced {@code 10^(18 * 2^k)} splitting. */
    private void writePositiveBigInteger(BigInteger v) {
        int bits = v.bitLength();
        if (bits < 64) {
            writeLong(v.longValue());
            return;
        }
        if (bits <= 120) {
            // Guaranteed 2^63 <= v < 2^120: exact 120-bit / 10^18 via 3 constant
            // 5^18 divisions (compiled to multiply-shift), avoiding MutableBigInteger.
            write120BitPositive(v, false);
            return;
        }
        int halfBits = bits >>> 1;
        int k = 0;
        while (k < MAX_POW10_SQUARE_INDEX && pow10Square(k + 1).bitLength() <= halfBits) {
            k++;
        }
        BigInteger[] qr = v.divideAndRemainder(pow10Square(k));
        writePositiveBigInteger(qr[0]);
        writePaddedBigInteger(qr[1], k);
    }

    /**
     * Split a positive {@code BigInteger} with {@code 64 <= v.bitLength() <= 120}
     * into {@code q = v / 10^18} and {@code r = v % 10^18} without allocating
     * {@code MutableBigInteger} or calling {@code BigInteger.divideAndRemainder}.
     * Since {@code 5^18 * 2^21 = 8 * 10^18 < Long.MAX_VALUE}, all three quotient
     * steps stay non-negative signed {@code long} divisions by a compile-time constant.
     */
    private void write120BitPositive(BigInteger v, boolean padHigh) {
        byte[] mag = v.toByteArray(); // length in [9, 16] for 64 <= bits <= 120
        int hiLen = mag.length - 8;   // 1..8
        long hi = ((long) LONG_BE.get(mag, 0)) >>> ((8 - hiLen) << 3);
        long lo = (long) LONG_BE.get(mag, hiLen);
        // Divide (hi * 2^64 + lo) by 10^18 = 2^18 * 5^18:
        // shift right by 18 bits -> (vHi * 2^64 + vLo) < 2^102, then divide by 5^18 in 22/21/21-bit chunks.
        long vHi = hi >>> 18;
        long vLo = (hi << 46) | (lo >>> 18);
        long a = (vHi << 22) | (vLo >>> 42);
        long q1 = a / FIVE_18;
        long r1 = a - q1 * FIVE_18;
        long b = (r1 << 21) | ((vLo >>> 21) & 0x1F_FFFFL);
        long q2 = b / FIVE_18;
        long r2 = b - q2 * FIVE_18;
        long c = (r2 << 21) | (vLo & 0x1F_FFFFL);
        long q3 = c / FIVE_18;
        long r3 = c - q3 * FIVE_18;
        long q = (q1 << 42) | (q2 << 21) | q3;
        long r = (r3 << 18) | (lo & 0x3_FFFFL);
        if (padHigh) {
            writeFixed18(q);
        } else {
            writeLong(q);
        }
        writeFixed18(r);
    }

    /** Emit {@code 0 <= v < 10^(18 << k)} padded with leading zeros to exact width {@code 18 << k}. */
    private void writePaddedBigInteger(BigInteger v, int k) {
        if (v.signum() == 0) {
            int count = 18 << k;
            ensureCapacity(count);
            int p = pos;
            Arrays.fill(buf, p, p + count, (byte) '0');
            pos = p + count;
            return;
        }
        if (k == 0) {
            writeFixed18(v.longValue());
            return;
        }
        if (k == 1) {
            // Guaranteed 0 < v < 10^36 < 2^120: emit 36 digits without BigInteger division.
            if (v.bitLength() < 64) {
                long lv = v.longValue();
                long q = lv / 1_000_000_000_000_000_000L;
                writeFixed18(q);
                writeFixed18(lv - q * 1_000_000_000_000_000_000L);
                return;
            }
            write120BitPositive(v, true);
            return;
        }
        BigInteger[] qr = v.divideAndRemainder(pow10Square(k - 1));
        writePaddedBigInteger(qr[0], k - 1);
        writePaddedBigInteger(qr[1], k - 1);
    }

    /** Emit {@code 0 <= v < 10^18} as exactly 18 zero-padded ASCII digits. */
    private void writeFixed18(long v) {
        ensureCapacity(18);
        int p = pos;
        int end = p + 18;
        pos = end;
        byte[] b = buf;
        Objects.checkFromIndexSize(p, 18, b.length);
        int hi = (int) (v / 1_000_000_000L);
        int lo = (int) (v - (long) hi * 1_000_000_000L);
        writeFixed9At(b, p + 9, hi);
        writeFixed9At(b, end, lo);
    }

    private static void writeFixed9At(byte[] b, int end, int v) {
        int q = v / 100;
        SHORT_NATIVE.set(b, end - 2, LONG_DIGIT_PAIRS[v - q * 100]);
        v = q; q = v / 100;
        SHORT_NATIVE.set(b, end - 4, LONG_DIGIT_PAIRS[v - q * 100]);
        v = q; q = v / 100;
        SHORT_NATIVE.set(b, end - 6, LONG_DIGIT_PAIRS[v - q * 100]);
        v = q; q = v / 100;
        SHORT_NATIVE.set(b, end - 8, LONG_DIGIT_PAIRS[v - q * 100]);
        b[end - 9] = (byte) ('0' + q);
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
            int wLen = wEnd - off;
            for (int i = 0; i < wLen; i++) {
                char c = scratch[i];
                if (c < 0x80) {
                    dst[p++] = (byte) c;
                } else if (c < 0x800) {
                    SHORT_LE.set(dst, p, (short) (0x80C0 | (c >> 6) | ((c & 0x3F) << 8)));
                    p += 2;
                } else if (Character.isHighSurrogate(c) && i + 1 < wLen
                        && Character.isLowSurrogate(scratch[i + 1])) {
                    int cp = Character.toCodePoint(c, scratch[++i]);
                    INT_LE.set(dst, p, 0x808080F0
                            | (cp >> 18)
                            | ((cp >> 4) & 0x3F00)
                            | ((cp << 10) & 0x3F0000)
                            | ((cp << 24) & 0x3F000000));
                    p += 4;
                } else if (Character.isSurrogate(c)) {
                    // Unpaired surrogate: Java's UTF-8 encoder replaces it with '?'.
                    dst[p++] = '?';
                } else {
                    dst[p + 2] = (byte) (0x80 | (c & 0x3F));
                    dst[p + 1] = (byte) (0x80 | ((c >> 6) & 0x3F));
                    dst[p] = (byte) (0xE0 | (c >> 12));
                    p += 3;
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
            int i = 0;
            byte[] dst;
            int p;
            if (len < ESCAPE_CHAR_MIN_LEN) {
                // Below 16 chars, fuse the clean-ASCII store into the scan loop
                // instead of calling String.getBytes (which invokes an
                // arraycopy stub on JDK < 27 Zen 4, JDK-8376794).
                dst = buf;
                p = pos;
                dst[p++] = '"';
                i = writeShortAscii(scratch, len, dst, p);
                p += i;
            } else if (ESCAPE_KERNEL_PRESENT) {
                dst = buf;
                p = pos;
                dst[p++] = '"';
                long res = escapeCharsVector(scratch, len, dst, p);
                if (res >= 0L) {
                    i = (int) res;
                    p += i;
                    if (i == len) {
                        dst[p++] = '"';
                        pos = p;
                        return;
                    }
                    final int start = i;
                    i = scanCleanAscii(scratch, start, len);
                    if (i > start) {
                        s.getBytes(start, i, dst, p);
                        p += i - start;
                    }
                } else {
                    finishVectorEscapedQuoted(scratch, len, p, res);
                    return;
                }
            } else {
                // Scan clean ASCII before loading dst/p so C2 keeps scratch
                // and loop index in GPRs throughout scanCleanAscii (#340).
                // Split the all-clean return so scratch dies before getBytes
                // and does not displace callee-saved registers across calls.
                i = scanCleanAscii(scratch, 0, len);
                dst = buf;
                p = pos;
                dst[p++] = '"';
                if (i == len) {
                    s.getBytes(0, len, dst, p);
                    p += len;
                    dst[p++] = '"';
                    pos = p;
                    return;
                }
                if (i > 0) {
                    s.getBytes(0, i, dst, p);
                    p += i;
                }
                pos = p;
                if (escapeWindow(scratch, i, len)) {
                    writeByte('"');
                } else {
                    buf[pos++] = '"';
                }
                return;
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
     * Write a JSON-escaped object key ({@code [prefix]"key":}) directly into this
     * buffer with a single capacity reservation and {@code pos} update (issue #376).
     * {@code prefixByte} is {@code '{'}, {@code ','}, or {@code 0} for no prefix.
     */
    @SuppressWarnings("deprecation")
    void writeJsonKey(String s, int prefixByte) {
        final int len = s.length();
        if (len > CHAR_SCRATCH_SIZE) {
            writeJsonKeyLong(s, prefixByte);
            return;
        }
        if (ESCAPE_KERNEL_PRESENT && len >= ESCAPE_CHAR_MIN_LEN) {
            ensureCapacity(len * 3 + 16);
            char[] scratch = charScratch();
            s.getChars(0, len, scratch, 0);
            byte[] dst = buf;
            int p = pos;
            if (prefixByte != 0) {
                SHORT_LE.set(dst, p, (short) (prefixByte | ('"' << 8)));
                p += 2;
            } else {
                dst[p++] = '"';
            }
            long res = escapeCharsVector(scratch, len, dst, p);
            if (res >= 0L) {
                int i = (int) res;
                p += i;
                if (i == len) {
                    SHORT_LE.set(dst, p, (short) 0x3A22);
                    pos = p + 2;
                    return;
                }
                final int start = i;
                i = scanCleanAscii(scratch, start, len);
                if (i > start) {
                    s.getBytes(start, i, dst, p);
                    p += i - start;
                }
                if (i == len) {
                    SHORT_LE.set(dst, p, (short) 0x3A22);
                    pos = p + 2;
                    return;
                }
                pos = p;
                finishEscapedKey(scratch, i, len);
                return;
            }
            finishVectorEscapedKey(scratch, len, p, res);
            return;
        }
        // Reserve exact clean-ASCII byte size (safe under forExactSize / parkOnFirstGrow);
        // rare escaped or non-ASCII keys grow inside escapeWindow().
        ensureCapacity(len + (prefixByte != 0 ? 4 : 3));
        char[] scratch = charScratch();
        s.getChars(0, len, scratch, 0);
        byte[] dst = buf;
        int p = pos;
        if (prefixByte != 0) {
            if (IS_LITTLE_ENDIAN) {
                SHORT_LE.set(dst, p, (short) (prefixByte | ('"' << 8)));
            } else {
                dst[p] = (byte) prefixByte;
                dst[p + 1] = '"';
            }
            p += 2;
        } else {
            dst[p++] = '"';
        }
        int i;
        if (len < ESCAPE_CHAR_MIN_LEN) {
            i = writeShortAscii(scratch, len, dst, p);
            p += i;
        } else {
            i = scanCleanAscii(scratch, 0, len);
            if (i == len) {
                s.getBytes(0, len, dst, p);
                p += len;
                if (IS_LITTLE_ENDIAN) {
                    SHORT_LE.set(dst, p, (short) 0x3A22);
                } else {
                    dst[p] = '"';
                    dst[p + 1] = ':';
                }
                pos = p + 2;
                return;
            }
            if (i > 0) {
                s.getBytes(0, i, dst, p);
                p += i;
            }
            pos = p;
            finishEscapedKey(scratch, i, len);
            return;
        }
        if (i == len) {
            if (IS_LITTLE_ENDIAN) {
                SHORT_LE.set(dst, p, (short) 0x3A22);
            } else {
                dst[p] = '"';
                dst[p + 1] = ':';
            }
            pos = p + 2;
            return;
        }
        pos = p;
        finishEscapedKey(scratch, i, len);
    }

    private void finishEscapedKey(char[] scratch, int i, int len) {
        escapeWindow(scratch, i, len);
        writeTwoBytes('"', ':');
    }

    private void finishVectorEscapedKey(char[] scratch, int len, int p, long res) {
        int i = (int) ((res >>> 31) & 0x7FFF_FFFFL);
        pos = p + (int) (res & 0x7FFF_FFFFL);
        boolean vecEscaped = (res & (1L << 62)) != 0L;
        if (i < len) {
            vecEscaped |= escapeWindow(scratch, i, len);
        }
        if (vecEscaped) {
            writeTwoBytes('"', ':');
        } else {
            int q = pos;
            SHORT_LE.set(buf, q, (short) 0x3A22);
            pos = q + 2;
        }
    }

    private void writeJsonKeyLong(String s, int prefixByte) {
        if (prefixByte != 0) writeByte(prefixByte);
        writeJsonString(s);
        writeByte(':');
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
            int i = 0;
            byte[] dst;
            int p;
            if (len < ESCAPE_CHAR_MIN_LEN) {
                // Below 16 chars, fuse the clean-ASCII store into the scan loop
                // instead of calling String.getBytes (which invokes an
                // arraycopy stub on JDK < 27 Zen 4, JDK-8376794).
                dst = buf; // capture after ensureCapacity, which may replace it
                p = pos;
                i = writeShortAscii(scratch, len, dst, p);
                p += i;
            } else if (ESCAPE_KERNEL_PRESENT) {
                dst = buf;
                p = pos;
                long res = escapeCharsVector(scratch, len, dst, p);
                if (res >= 0L) {
                    i = (int) res;
                    p += i;
                    if (i == len) {
                        pos = p;
                        return false;
                    }
                    final int start = i;
                    i = scanCleanAscii(scratch, start, len);
                    if (i > start) {
                        s.getBytes(start, i, dst, p);
                        p += i - start;
                    }
                } else {
                    return finishVectorEscapedBody(scratch, len, p, res);
                }
            } else {
                // Scan clean ASCII before loading dst/p so C2 keeps scratch
                // and loop index in GPRs throughout scanCleanAscii (#340).
                i = scanCleanAscii(scratch, 0, len);
                dst = buf;
                p = pos;
                if (i == len) {
                    s.getBytes(0, len, dst, p);
                    pos = p + len;
                    return false;
                }
                if (i > 0) {
                    s.getBytes(0, i, dst, p);
                    p += i;
                }
                pos = p;
                return escapeWindow(scratch, i, len);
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
     * Scan clean printable ASCII chars starting at {@code i}. Short strings
     * (&lt; {@link #CLEAN_SWAR_MIN}) use the tiny table loop; longer strings
     * first take the 4-chars-per-long SWAR scan (FFM {@link MemorySegment} on
     * JVMs, plain {@code char[]} packing on GraalVM Native Image — issue #359),
     * then finish any tail (or locate the first bad char of the failing 4-char
     * word) with the table loop.
     */
    private int scanCleanAscii(char[] scratch, int i, int len) {
        if (len - i >= CLEAN_SWAR_MIN) {
            i = IS_NATIVE_IMAGE
                    ? scanCleanAsciiSwarChars(scratch, i, len)
                    : scanCleanAsciiSwar(i, len, charSegment);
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
     * 64-bit SWAR clean-ASCII scan over 4 UTF-16 chars per iteration via
     * {@link MemorySegment}. Stops at the start of the first 4-char word
     * containing a non-clean char; the caller's table loop finds the exact
     * first bad char.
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
     * Native-Image 64-bit SWAR clean-ASCII scan packing 4 {@code char[]} loads
     * without {@link MemorySegment} (issue #359). Avoids Substrate VM's AOT
     * {@code MemorySegment.get} check overhead (~45 ns/iter) while running
     * faster than per-char table scanning across medium and long strings.
     */
    static int scanCleanAsciiSwarChars(char[] scratch, int i, int len) {
        int limit = len - 4;
        while (i <= limit) {
            long w = (long) scratch[i]
                    | ((long) scratch[i + 1] << 16)
                    | ((long) scratch[i + 2] << 32)
                    | ((long) scratch[i + 3] << 48);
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
            if (!IS_NATIVE_IMAGE) {
                charSegment = MemorySegment.ofArray(c);
            }
        }
        return c;
    }

    /**
     * Fused single-pass escape + UTF-8 encoder over a scratch window (issue #358):
     * uses {@link #CLEAN_ASCII_ID} for 1-branch clean ASCII copies,
     * {@link #ESCAPE_PAIRS_LE} / {@link #CTRL_HEX_PAIRS_LE} with packed
     * {@code VarHandle} stores for escapes, and {@code SHORT_LE}/{@code INT_LE}
     * for 2/4-byte UTF-8 while keeping {@code dst}/{@code p} in registers.
     *
     * <p>Stays above C2's {@code FreqInlineSize} (325 B) so it remains out-of-line
     * from {@link #writeJsonString} and {@link #escapeJsonToBytes}, preserving
     * clean-ASCII register allocation and avoiding inner-loop spills.</p>
     *
     * @return true when any escape sequence was emitted in this window
     */
    private boolean escapeWindow(char[] a, int start, int end) {
        int count = end - start;
        if (count <= 0) {
            return false;
        }
        ensureCapacity(count * 3);
        long res = escapeWindowLoop(a, start, end, this.buf, this.pos);
        if (res >= 0L) {
            this.pos = (int) res;
            return (res >>> 32) != 0L;
        }
        return escapeWindowGrow(a, end, res);
    }

    /**
     * Call-free inner loop of {@link #escapeWindow}: single flat loop with zero
     * method calls and no {@code this} reference so C2 keeps {@code a}, {@code i},
     * {@code dst}, and {@code p} in registers with zero stack/XMM spills across
     * both sparse-ASCII and dense-escape / multi-script UTF-8 strings.
     *
     * <p>Returns {@code (escaped ? 1L << 32 : 0L) | (newPos & 0xFFFF_FFFFL)} on
     * completion, or {@code Long.MIN_VALUE | ((long) nextI << 32) | (p & 0xFFFF_FFFFL)}
     * when a rare 6-byte \\u00XX control escape needs buffer growth.</p>
     */
    private static long escapeWindowLoop(char[] a, int start, int end, final byte[] dst, int p) {
        Objects.checkFromToIndex(start, end, a.length);
        boolean escaped = false;
        for (int i = start; i < end; i++) {
            char c = a[i];
            if (c < 0x80) {
                if (CLEAN_ASCII_ID[c & 0x7F] == c) {
                    dst[p++] = (byte) c;
                } else {
                    escaped = true;
                    short pair = ESCAPE_PAIRS_LE[c & 0x7F];
                    if (pair != 0) {
                        SHORT_LE.set(dst, p, pair);
                        p += 2;
                    } else {
                        // Control character: \\u00XX (6 bytes > 3-byte per-char budget)
                        int needed = (end - i) * 3 + 3;
                        if (needed > dst.length - p) {
                            return Long.MIN_VALUE | ((long) i << 32) | (p & 0xFFFF_FFFFL);
                        }
                        INT_LE.set(dst, p, 0x3030755C);
                        SHORT_LE.set(dst, p + 4, CTRL_HEX_PAIRS_LE[c & 0x1F]);
                        p += 6;
                    }
                }
            } else if (c < 0x800) {
                SHORT_LE.set(dst, p, (short) (0x80C0 | (c >> 6) | ((c & 0x3F) << 8)));
                p += 2;
            } else if ((c & 0xF800) != 0xD800) {
                dst[p + 2] = (byte) (0x80 | (c & 0x3F));
                dst[p + 1] = (byte) (0x80 | ((c >> 6) & 0x3F));
                dst[p] = (byte) (0xE0 | (c >> 12));
                p += 3;
            } else if (c < 0xDC00 && i + 1 < end && (a[i + 1] & 0xFC00) == 0xDC00) {
                int cp = Character.toCodePoint(c, a[++i]);
                INT_LE.set(dst, p, 0x808080F0
                        | (cp >> 18)
                        | ((cp >> 4) & 0x3F00)
                        | ((cp << 10) & 0x3F0000)
                        | ((cp << 24) & 0x3F000000));
                p += 4;
            } else {
                // Unpaired surrogate: Java's UTF-8 encoder writes '?'.
                dst[p++] = '?';
            }
        }
        return (escaped ? (1L << 32) : 0L) | (p & 0xFFFF_FFFFL);
    }

    /** Cold grow-and-resume when \\u00XX control escapes exhaust the initial 3x window budget. */
    private boolean escapeWindowGrow(char[] a, int end, long res) {
        this.pos = (int) res;
        int nextI = (int) ((res >>> 32) & 0x7FFF_FFFFL);
        // Reserve worst-case 6 bytes/char for the remainder so escapeWindowLoop completes in one pass.
        grow((end - nextI) * 6);
        long res2 = escapeWindowLoop(a, nextI, end, this.buf, this.pos);
        this.pos = (int) res2;
        return true;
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
    void ensureCapacity(int needed) {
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
