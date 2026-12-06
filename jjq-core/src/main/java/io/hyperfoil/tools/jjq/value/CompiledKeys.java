package io.hyperfoil.tools.jjq.value;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Caller-compiled expected object keys for strict parsing (issue #1
 * exploration): compile once per stable shape (REST endpoint DTO,
 * repeated feed), reuse across requests.
 *
 * <p>Keys are interned at compile time, so a byte-exact hit returns the
 * canonical instance with no hash computation and no table probes. Any
 * mismatch (different order, extra keys, escaped spellings, longer or
 * shorter input) falls back to the full interning path per key, and
 * duplicate detection runs unchanged — the schema is an expectation
 * about untrusted input, never a guarantee. Pass {@code null} (or use
 * the two-argument overloads) for today's behavior, byte-identical.</p>
 */
public final class CompiledKeys {

    final String[] keys;
    final byte[][] bytes;
    /** Pre-built word-level matcher when keys are non-empty, unique, <= MAX_SPECULATIVE_KEYS, and key 0 is plain. */
    final JqValues.JsonByteReader.KeyShape shape;

    private CompiledKeys(String[] keys, byte[][] bytes, JqValues.JsonByteReader.KeyShape shape) {
        this.keys = keys;
        this.bytes = bytes;
        this.shape = shape;
    }

    /**
     * Compile expected keys. Each name is interned once here, so later
     * hits resolve to canonical instances.
     *
     * @param keys the expected key names in order (non-null, non-empty entries)
     * @return the compiled schema (never null)
     * @throws NullPointerException if {@code keys} or an entry is null
     */
    public static CompiledKeys of(String... keys) {
        Objects.requireNonNull(keys, "keys");
        int n = keys.length;
        String[] canonical = new String[n];
        byte[][] encodings = new byte[n][];
        boolean unique = n > 0 && n <= JqValues.JsonByteReader.MAX_SPECULATIVE_KEYS;
        java.util.HashSet<String> seen = (unique && n > 8) ? new java.util.HashSet<>(n * 2) : null;
        for (int i = 0; i < n; i++) {
            Objects.requireNonNull(keys[i], "keys[" + i + "]");
            String canon = JqValues.internFieldName(keys[i]);
            canonical[i] = canon;
            if (unique) {
                if (seen != null) {
                    if (!seen.add(canon)) unique = false;
                } else {
                    for (int j = 0; j < i; j++) {
                        if (canonical[j] == canon || canonical[j].equals(canon)) {
                            unique = false;
                            break;
                        }
                    }
                }
            }
            byte[] encoded = keys[i].getBytes(StandardCharsets.UTF_8);
            // Any key containing '"', '\\', an unescaped control byte or an
            // unpaired surrogate cannot match raw JSON bytes directly; mark
            // null so KeyShape and parseKeyWithSchema fall back to parseAndInternKeyBytes.
            boolean clean = !JqValues.hasUnpairedSurrogate(keys[i]);
            if (clean) {
                for (byte b : encoded) {
                    int ub = b & 0xFF;
                    if (ub == '"' || ub == '\\' || ub < 0x20) {
                        clean = false;
                        break;
                    }
                }
            }
            encodings[i] = clean ? encoded : null;
        }
        JqValues.JsonByteReader.KeyShape shape = unique
                ? JqValues.JsonByteReader.KeyShape.of(canonical, encodings)
                : null;
        return new CompiledKeys(canonical, encodings, shape);
    }

    /** @return the number of compiled keys */
    public int size() {
        return keys.length;
    }
}
