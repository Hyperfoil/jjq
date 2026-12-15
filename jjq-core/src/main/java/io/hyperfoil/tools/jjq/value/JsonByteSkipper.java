package io.hyperfoil.tools.jjq.value;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Zero-allocation SWAR JSON byte skipper and path-guided extractor (issue #211).
 *
 * <p>Navigates raw UTF-8 JSON bytes directly for simple path plans
 * (chained field/index lookups, fused array field collection, and flat object
 * projection), materializing only the matched value(s) via
 * {@link JqValues#parseValueBytes}. Any unsupported construct, escaped wire
 * key, type mismatch, or malformed/truncated input returns {@code null} so
 * the caller falls back cleanly to full {@link JqValues#parse(byte[], int, int)}.</p>
 */
final class JsonByteSkipper {

    private static final int NOT_FOUND = -1;
    private static final int FALLBACK = -2;

    // Pre-allocated type strings so extractType allocates zero objects.
    private static final JqString TYPE_NULL = JqString.of("null");
    private static final JqString TYPE_BOOLEAN = JqString.of("boolean");
    private static final JqString TYPE_NUMBER = JqString.of("number");
    private static final JqString TYPE_STRING = JqString.of("string");
    private static final JqString TYPE_ARRAY = JqString.of("array");
    private static final JqString TYPE_OBJECT = JqString.of("object");

    /**
     * Optional accelerated container skipper (jjq-vector, issue #211
     * Phase 3B), discovered once. Null when the module is absent — the
     * scalar SWAR path below then runs unchanged, keeping jjq-core
     * dependency-free. The enabled check reads a system property, so
     * each public entry point resolves it ONCE per extraction and
     * threads the resolved reference down (null = scalar), never per
     * skipped container.
     */
    private static final JsonByteSkipKernel VECTOR_KERNEL = loadVectorKernel();

    private static JsonByteSkipKernel loadVectorKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonByteSkipKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Resolve the vector kernel for one extraction: null when absent,
     * disabled, or the scalar fallback is requested. */
    private static JsonByteSkipKernel resolveKernel() {
        JsonByteSkipKernel kernel = VECTOR_KERNEL;
        return kernel != null && kernel.isEnabled() ? kernel : null;
    }

    private JsonByteSkipper() {}

    /**
     * Encode a field name to clean raw UTF-8 bytes suitable for direct wire
     * matching, or {@code null} if it contains {@code '"'}, {@code '\\'},
     * a control byte {@code < 0x20}, or an unpaired UTF-16 surrogate (which
     * UTF-8 encoding would silently replace with {@code '?'}).
     */
    static byte[] cleanUtf8Key(String name) {
        if (JqValues.hasUnpairedSurrogate(name)) {
            return null;
        }
        byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
        for (byte b : encoded) {
            int ub = b & 0xFF;
            if (ub == '"' || ub == '\\' || ub < 0x20) {
                return null;
            }
        }
        return encoded;
    }

    /**
     * Navigate optional prefix steps, then extract {@code keys} from the
     * target without materializing its values: object keys are parsed
     * (escapes decode exactly like the lenient parser) while their values
     * are skipped structurally, then sorted with the same natural order
     * as {@code JqObject.sortedKeys}; array targets emit the index range
     * {@code [0, ..., n-1]} from a raw count. Nulls and scalars return
     * {@code null} so the fallback produces the exact jq errors
     * ("null has no keys", "number has no keys", ...).
     */
    static JqValue extractKeys(byte[] bytes, int offset, int length,
                               byte[][] prefixFields, int[] prefixIndices) {
        return extractKeys(bytes, offset, length, prefixFields, prefixIndices, true);
    }

    static JqValue extractKeysUnsorted(byte[] bytes, int offset, int length,
                                       byte[][] prefixFields, int[] prefixIndices) {
        return extractKeys(bytes, offset, length, prefixFields, prefixIndices, false);
    }

    private static JqValue extractKeys(byte[] bytes, int offset, int length,
                                       byte[][] prefixFields, int[] prefixIndices,
                                       boolean sort) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null; // NOT_FOUND (null errors) or FALLBACK
        }
        if (pos >= end) return null;
        int p = skipWs(bytes, pos, end);
        if (p >= end) return null;
        byte b = bytes[p];
        if (b == '[') {
            if (!sort) return null; // keys_unsorted requires object input -> VM error
            long count = countArray(bytes, p, end, kernel);
            if (count < 0) return null;
            JqValue[] indices = new JqValue[(int) count];
            for (int i = 0; i < count; i++) indices[i] = JqNumber.of(i);
            return JqArray.ofTrusted(indices);
        }
        if (b == '{') return objectKeys(bytes, p, end, kernel, sort);
        return null; // null and scalars: exact errors via fallback
    }

    /**
     * Extract the keys of the object at {@code objPos}: each key string is
     * materialized (so escapes and Unicode decode identically to a full
     * parse) while its value is skipped. Duplicate keys are kept, matching
     * lenient {@code JqObject} semantics. Trailing commas decline.
     */
    private static JqValue objectKeys(byte[] d, int objPos, int end,
                                      JsonByteSkipKernel kernel, boolean sort) {
        int p = skipWs(d, objPos + 1, end);
        if (p >= end) return null;
        if (d[p] == '}') return JqArray.EMPTY;
        var reader = new JqValues.JsonByteReader(d, p, end);
        var keys = new java.util.ArrayList<String>();
        while (true) {
            if (p >= end || d[p] != '"') return null;
            reader.pos = p;
            JqValue key = JqValues.parseValueBytes(reader, 0);
            if (!(key instanceof JqString s)) return null;
            keys.add(s.stringValue());
            p = reader.pos;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return null;
            p = skipWs(d, p + 1, end);
            if (p >= end) return null;
            int afterVal = skipValue(d, p, end, kernel);
            if (afterVal < 0) return null;
            p = skipWs(d, afterVal, end);
            if (p >= end) return null;
            byte sep = d[p];
            if (sep == '}') break;
            if (sep != ',') return null;
            p = skipWs(d, p + 1, end);
            if (p >= end) return null;
            if (d[p] == '}') return null; // trailing comma: lenient errors on objects
        }
        String[] arr = keys.toArray(new String[0]);
        if (sort) java.util.Arrays.sort(arr); // same natural order as JqObject.sortedKeys()
        JqValue[] wrapped = new JqValue[arr.length];
        for (int i = 0; i < arr.length; i++) wrapped[i] = JqString.of(arr[i]);
        return JqArray.ofTrusted(wrapped);
    }

    /**
     * Navigate optional prefix steps, then count the target without
     * materializing it: array elements or object entries are skipped
     * structurally and counted (the vector kernel accelerates the
     * skipping), a {@code null} target is length 0, and a string target
     * materializes just that one value. Numbers, booleans, and anything
     * the lenient parser would treat specially (trailing commas) return
     * {@code null} so the fallback applies the exact VM semantics.
     */
    static JqValue extractLength(byte[] bytes, int offset, int length,
                                 byte[][] prefixFields, int[] prefixIndices) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos == FALLBACK) return null;
            if (pos == NOT_FOUND) return JqNumber.of(0); // null target: length 0
        }
        if (pos >= end) return null;
        int p = skipWs(bytes, pos, end);
        if (p >= end) return null;
        byte b = bytes[p];
        if (b == 'n') {
            return isNullLiteral(bytes, p, end) ? JqNumber.of(0) : null;
        }
        if (b == '"') {
            var reader = new JqValues.JsonByteReader(bytes, p, end);
            JqValue v = JqValues.parseValueBytes(reader, 0);
            return v instanceof JqString s ? JqNumber.of(s.length()) : null;
        }
        if (b == '[') {
            long count = countArray(bytes, p, end, kernel);
            return count < 0 ? null : JqNumber.of(count);
        }
        if (b == '{') return countObjectEntries(bytes, p, end, kernel);
        return null; // numbers, booleans: VM semantics via fallback
    }

    /**
     * Count comma-separated values inside the array starting after the
     * {@code '['} at {@code arrPos}. Anything the strict-shaped loop does
     * not recognize (including trailing commas, which the lenient parser
     * tolerates by adding an element) declines with -1.
     */
    private static long countArray(byte[] d, int arrPos, int end,
                                   JsonByteSkipKernel kernel) {
        int p = skipWs(d, arrPos + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return 0;
        long count = 0;
        while (true) {
            int afterVal = skipValue(d, p, end, kernel);
            if (afterVal < 0) return -1;
            count++;
            if (count > Integer.MAX_VALUE) return -1;
            p = skipWs(d, afterVal, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return count;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            if (d[p] == ']') return -1; // trailing comma: lenient semantics differ
        }
    }

    /** Count comma-separated key/value pairs inside the object at
     * {@code objPos}. Keys may contain escapes (skipped, not matched);
     * trailing commas decline. */
    private static JqValue countObjectEntries(byte[] d, int objPos, int end,
                                               JsonByteSkipKernel kernel) {
        int p = skipWs(d, objPos + 1, end);
        if (p >= end) return null;
        if (d[p] == '}') return JqNumber.of(0);
        long count = 0;
        while (true) {
            if (p >= end || d[p] != '"') return null;
            p = skipString(d, p, end); // escape-aware: counting does not match content
            if (p < 0) return null;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return null;
            p = skipWs(d, p + 1, end);
            if (p >= end) return null;
            int afterVal = skipValue(d, p, end, kernel);
            if (afterVal < 0) return null;
            count++;
            if (count > Integer.MAX_VALUE) return null;
            p = skipWs(d, afterVal, end);
            if (p >= end) return null;
            byte sep = d[p];
            if (sep == '}') return JqNumber.of(count);
            if (sep != ',') return null;
            p = skipWs(d, p + 1, end);
            if (p >= end) return null;
            if (d[p] == '}') return null; // trailing comma: lenient semantics differ
        }
    }

    /**
     * Navigate a chain of field and non-negative array-index steps and
     * materialize the target value. Returns {@code null} to signal fallback
     * to full parsing.
     */
    static JqValue extractPath(byte[] bytes, int offset, int length,
                               byte[][] fieldSteps, int[] indexSteps) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        int targetPos = navigateChain(bytes, pos, end, fieldSteps, indexSteps, kernel);
        if (targetPos == FALLBACK) return null;
        if (targetPos == NOT_FOUND) return JqNull.NULL;

        var reader = new JqValues.JsonByteReader(bytes, targetPos, end);
        return JqValues.parseValueBytes(reader, 0);
    }

    /**
     * Navigate optional prefix steps to an array, then extract a tail chain
     * from each element without allocating intermediate element objects.
     * Returns {@code null} to signal fallback to full parsing.
     */
    static JqValue extractCollectField(byte[] bytes, int offset, int length,
                                       byte[][] prefixFields, int[] prefixIndices,
                                       byte[][] tailFields, int[] tailIndices) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null; // NOT_FOUND or FALLBACK -> preserve exact error/empty semantics
        }
        if (pos >= end || bytes[pos] != '[') return null;

        int p = skipWs(bytes, pos + 1, end);
        if (p >= end) return null;
        if (bytes[p] == ']') return JqArray.EMPTY;

        boolean singleFieldTail = tailFields.length == 1 && tailFields[0] != null;
        byte[] singleField = singleFieldTail ? tailFields[0] : null;
        var builder = JqArray.arrayBuilder(16);
        var reader = new JqValues.JsonByteReader(bytes, p, end);

        while (true) {
            if (singleFieldTail && bytes[p] == '{') {
                int valPos = findFieldValue(bytes, p, end, singleField, kernel);
                if (valPos == FALLBACK) return null;
                if (valPos == NOT_FOUND) {
                    builder.add(JqNull.NULL);
                    p = skipContainer(bytes, p, end, kernel);
                    if (p < 0) return null;
                } else {
                    reader.pos = valPos;
                    builder.add(JqValues.parseValueBytes(reader, 0));
                    p = skipToContainerEnd(bytes, reader.pos, end, kernel);
                    if (p < 0) return null;
                }
            } else if (isNullLiteral(bytes, p, end)) {
                builder.add(JqNull.NULL);
                p += 4;
            } else if (!singleFieldTail && (bytes[p] == '{' || bytes[p] == '[')) {
                int valPos = navigateChain(bytes, p, end, tailFields, tailIndices, kernel);
                if (valPos == FALLBACK) return null;
                if (valPos == NOT_FOUND) {
                    builder.add(JqNull.NULL);
                } else {
                    reader.pos = valPos;
                    builder.add(JqValues.parseValueBytes(reader, 0));
                }
                p = skipContainer(bytes, p, end, kernel);
                if (p < 0) return null;
            } else {
                return null;
            }

            p = skipWs(bytes, p, end);
            if (p >= end) return null;
            byte sep = bytes[p];
            if (sep == ']') {
                return builder.build();
            }
            if (sep != ',') return null;
            p = skipWs(bytes, p + 1, end);
            if (p >= end) return null;
        }
    }

    /**
     * Navigate optional prefix steps to an object, then extract a fixed set of
     * fields into a new {@link JqObject} sharing {@code outKeys}. Stops early
     * once every distinct requested source field has been matched. Returns
     * {@code null} to signal fallback to full parsing.
     */
    static JqValue extractObjectFields(byte[] bytes, int offset, int length,
                                       byte[][] prefixFields, int[] prefixIndices,
                                       String[] outKeys, byte[][] srcFields) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos == FALLBACK) return null;
            if (pos == NOT_FOUND) {
                JqValue[] nulls = new JqValue[outKeys.length];
                Arrays.fill(nulls, JqNull.NULL);
                return JqObject.ofArrays(outKeys, nulls, outKeys.length);
            }
        }
        if (pos >= end) return null;
        return extractObjectAt(bytes, pos, end, kernel, outKeys, srcFields);
    }

    /**
     * Extract a fixed set of fields from the object (or null literal) at
     * {@code pos}: keys are matched on raw bytes, matched values
     * materialize, unmatched values skip structurally, and the scan stops
     * early once every distinct requested source field has matched. A
     * null literal projects to all-null fields like jq. Returns
     * {@code null} for non-object scalars and anything the loop does not
     * recognize (escaped wire keys, malformed input) — callers translate
     * that into fallback.
     */
    private static JqObject extractObjectAt(byte[] d, int pos, int end,
                                            JsonByteSkipKernel kernel,
                                            String[] outKeys, byte[][] srcFields) {
        int n = outKeys.length;
        if (pos >= end) return null;
        if (isNullLiteral(d, pos, end)) {
            JqValue[] nulls = new JqValue[n];
            Arrays.fill(nulls, JqNull.NULL);
            return JqObject.ofArrays(outKeys, nulls, n);
        }
        if (d[pos] != '{') return null;

        JqValue[] values = new JqValue[n];
        int remaining = n;
        int p = skipWs(d, pos + 1, end);
        if (p >= end) return null;
        if (d[p] == '}') {
            Arrays.fill(values, JqNull.NULL);
            return JqObject.ofArrays(outKeys, values, n);
        }

        var reader = new JqValues.JsonByteReader(d, p, end);
        while (true) {
            if (p >= end || d[p] != '"') return null;
            int keyStart = p + 1;
            int afterQuote = skipUnescapedKey(d, p, end);
            if (afterQuote < 0) return null;
            int keyLen = (afterQuote - 1) - keyStart;

            int colonPos = skipWs(d, afterQuote, end);
            if (colonPos >= end || d[colonPos] != ':') return null;
            int valStart = skipWs(d, colonPos + 1, end);
            if (valStart >= end) return null;

            int matchedSlot = -1;
            for (int j = 0; j < n; j++) {
                if (values[j] != null) continue;
                byte[] expected = srcFields[j];
                if (expected.length == keyLen
                        && Arrays.equals(d, keyStart, keyStart + keyLen, expected, 0, keyLen)) {
                    matchedSlot = j;
                    break;
                }
            }

            if (matchedSlot >= 0) {
                reader.pos = valStart;
                JqValue parsed = JqValues.parseValueBytes(reader, 0);
                values[matchedSlot] = parsed;
                remaining--;
                // Also fill any alias slots requesting the same source field
                byte[] matchedKey = srcFields[matchedSlot];
                for (int j = matchedSlot + 1; j < n; j++) {
                    if (values[j] == null && srcFields[j].length == keyLen
                            && Arrays.equals(matchedKey, srcFields[j])) {
                        values[j] = parsed;
                        remaining--;
                    }
                }
                if (remaining == 0) {
                    if (!canStopObjectScan(d, reader.pos, end)) return null;
                    return JqObject.ofArrays(outKeys, values, n);
                }
                p = reader.pos;
            } else {
                p = skipValue(d, valStart, end, kernel);
                if (p < 0) return null;
            }

            p = skipWs(d, p, end);
            if (p >= end) return null;
            byte sep = d[p];
            if (sep == '}') {
                for (int j = 0; j < n; j++) {
                    if (values[j] == null) values[j] = JqNull.NULL;
                }
                return JqObject.ofArrays(outKeys, values, n);
            }
            if (sep != ',') return null;
            p = skipWs(d, p + 1, end);
        }
    }

    /**
     * Guard the early-stop path after all requested fields matched: keep the
     * documented tolerant stop for a truncated remainder (end or a quoted next
     * key), but decline malformed immediate continuations (e.g. {@code ", GARBAGE"}
     * or a trailing comma before {@code }}) so the fallback reports the VM error.
     */
    private static boolean canStopObjectScan(byte[] d, int p, int end) {
        int t = skipWs(d, p, end);
        if (t >= end) return true;
        byte sep = d[t];
        if (sep == '}') return true;
        if (sep != ',') return false;
        int next = skipWs(d, t + 1, end);
        return next < end && d[next] == '"';
    }

    /**
     * Navigate optional prefix steps to an array, then project each element
     * through a fixed set of fields (the collect-object shape
     * {@code [.prefix[] | {a, b}]}): per element the projection stops as
     * soon as every requested field matched and the rest of the element
     * skips structurally (the vector kernel accelerates the skipping);
     * null elements project to all-null objects like jq. Non-object
     * elements and anything the loop does not recognize return
     * {@code null} to signal fallback.
     */
    static JqValue extractCollectObject(byte[] bytes, int offset, int length,
                                        byte[][] prefixFields, int[] prefixIndices,
                                        String[] outKeys, byte[][] srcFields) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null; // NOT_FOUND or FALLBACK -> exact empty/error semantics
        }
        if (pos >= end || bytes[pos] != '[') return null;

        int p = skipWs(bytes, pos + 1, end);
        if (p >= end) return null;
        if (bytes[p] == ']') return JqArray.EMPTY;

        var builder = JqArray.arrayBuilder(16);
        while (true) {
            JqObject obj;
            if (isNullLiteral(bytes, p, end)) {
                obj = extractObjectAt(bytes, p, end, kernel, outKeys, srcFields);
                p += 4;
            } else if (bytes[p] == '{') {
                obj = extractObjectAt(bytes, p, end, kernel, outKeys, srcFields);
                if (obj == null) return null;
                p = skipContainer(bytes, p, end, kernel);
                if (p < 0) return null;
            } else {
                return null; // scalar/array elements: exact errors via fallback
            }
            if (obj == null) return null;
            builder.add(obj);

            p = skipWs(bytes, p, end);
            if (p >= end) return null;
            byte sep = bytes[p];
            if (sep == ']') {
                return builder.build();
            }
            if (sep != ',') return null;
            p = skipWs(bytes, p + 1, end);
            if (p >= end) return null;
            if (bytes[p] == ']') return null; // trailing comma: lenient semantics differ
        }
    }

    private static int navigateChain(byte[] d, int pos, int end,
                                     byte[][] fieldSteps, int[] indexSteps,
                                     JsonByteSkipKernel kernel) {
        int p = pos;
        for (int s = 0; s < fieldSteps.length; s++) {
            byte[] field = fieldSteps[s];
            if (field != null) {
                p = findFieldValue(d, p, end, field, kernel);
            } else {
                p = findArrayElement(d, p, end, indexSteps[s], kernel);
            }
            if (p < 0) return p; // NOT_FOUND or FALLBACK
        }
        return p;
    }

    /**
     * Find the value start offset for {@code target} inside the JSON object at
     * {@code objPos}. Returns {@link #NOT_FOUND} when absent (or on {@code null}),
     * or {@link #FALLBACK} on non-object, escaped wire key, or malformed input.
     */
    private static int findFieldValue(byte[] d, int objPos, int end, byte[] target,
                                      JsonByteSkipKernel kernel) {
        if (objPos >= end) return FALLBACK;
        byte first = d[objPos];
        if (first != '{') {
            return isNullLiteral(d, objPos, end) ? NOT_FOUND : FALLBACK;
        }
        int p = skipWs(d, objPos + 1, end);
        if (p >= end) return FALLBACK;
        if (d[p] == '}') return NOT_FOUND;

        final int targetLen = target.length;
        while (true) {
            if (p >= end || d[p] != '"') return FALLBACK;
            int start = p + 1;
            int close = start + targetLen;
            if (close < end && d[close] == '"'
                    && Arrays.equals(d, start, close, target, 0, targetLen)) {
                int colon = skipWs(d, close + 1, end);
                if (colon >= end || d[colon] != ':') return FALLBACK;
                int valPos = skipWs(d, colon + 1, end);
                return valPos < end ? valPos : FALLBACK;
            }
            // Non-matching key: skip via SWAR, falling back on any backslash escape
            int afterQuote = skipUnescapedKey(d, p, end);
            if (afterQuote < 0) return FALLBACK;
            int colon = skipWs(d, afterQuote, end);
            if (colon >= end || d[colon] != ':') return FALLBACK;
            int afterVal = skipValue(d, colon + 1, end, kernel);
            if (afterVal < 0) return FALLBACK;
            p = skipWs(d, afterVal, end);
            if (p >= end) return FALLBACK;
            byte sep = d[p];
            if (sep == '}') return NOT_FOUND;
            if (sep != ',') return FALLBACK;
            p = skipWs(d, p + 1, end);
        }
    }

    /**
     * Find the element start offset at {@code targetIndex} (>= 0) inside the
     * JSON array at {@code arrPos}. Returns {@link #NOT_FOUND} when out of
     * bounds (or on {@code null}), or {@link #FALLBACK} on non-array/malformed.
     */
    private static int findArrayElement(byte[] d, int arrPos, int end, int targetIndex,
                                        JsonByteSkipKernel kernel) {
        if (arrPos >= end) return FALLBACK;
        byte first = d[arrPos];
        if (first != '[') {
            return isNullLiteral(d, arrPos, end) ? NOT_FOUND : FALLBACK;
        }
        int p = skipWs(d, arrPos + 1, end);
        if (p >= end) return FALLBACK;
        if (d[p] == ']') return NOT_FOUND;

        int idx = 0;
        while (true) {
            if (idx == targetIndex) return p;
            int afterVal = skipValue(d, p, end, kernel);
            if (afterVal < 0) return FALLBACK;
            p = skipWs(d, afterVal, end);
            if (p >= end) return FALLBACK;
            byte sep = d[p];
            if (sep == ']') return NOT_FOUND;
            if (sep != ',') return FALLBACK;
            p = skipWs(d, p + 1, end);
            if (p >= end) return FALLBACK;
            idx++;
        }
    }

    /**
     * Skip an unescaped key string starting at opening quote {@code pos}.
     * Returns the offset immediately after the closing quote, or {@link #FALLBACK}
     * if a backslash escape or EOF is encountered.
     */
    static int skipUnescapedKey(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                return (bsHits & (hit & -hit)) == 0 ? p + 1 : FALLBACK;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') return FALLBACK;
            p++;
        }
        return FALLBACK;
    }

    /**
     * Skip any JSON string starting at opening quote {@code pos}, handling
     * backslash escapes. Returns offset past closing quote, or {@link #FALLBACK}.
     */
    static int skipString(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) return p + 1;
                p += 2; // skip backslash and escaped byte
                continue;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') {
                p += 2;
                continue;
            }
            p++;
        }
        return FALLBACK;
    }

    /** Skip a JSON object or array starting at its opening {@code '{'} or {@code '['}. */
    static int skipContainer(byte[] d, int pos, int end, JsonByteSkipKernel kernel) {
        return skipToContainerEnd(d, pos + 1, end, kernel);
    }

    /**
     * Advance from inside an already-open container (depth = 1) to the byte
     * immediately past its matching closing brace/bracket. Dispatches to the
     * jjq-vector kernel resolved by the caller's entry point (null = scalar).
     */
    private static int skipToContainerEnd(byte[] d, int startPos, int end,
                                          JsonByteSkipKernel kernel) {
        if (kernel != null) {
            return kernel.skipToContainerEnd(d, startPos, end, JqValues.MAX_PARSE_DEPTH);
        }
        return skipToContainerEndScalar(d, startPos, end);
    }

    private static final long STRUCT_MASK_BYTES = 0xDFDFDFDFDFDFDFDFL;
    private static final long OPEN_VALUE_BYTES = 0x5B5B5B5B5B5B5B5BL;
    private static final long CLOSE_VALUE_BYTES = 0x5D5D5D5D5D5D5D5DL;
    private static final long LOW7_BYTES = 0x7F7F7F7F7F7F7F7FL;

    private static int skipToContainerEndScalar(byte[] d, int startPos, int end) {
        int depth = 1;
        int p = startPos;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quotes = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            // Structural bytes: openings { [ match (b & 0xDF) == 0x5B,
            // closings } ] match (b & 0xDF) == 0x5D.
            long openX = (word & STRUCT_MASK_BYTES) ^ OPEN_VALUE_BYTES;
            long opensMatch = ~(((openX & LOW7_BYTES) + LOW7_BYTES) | openX | LOW7_BYTES);
            long closeX = (word & STRUCT_MASK_BYTES) ^ CLOSE_VALUE_BYTES;
            long closesMatch = ~(((closeX & LOW7_BYTES) + LOW7_BYTES) | closeX | LOW7_BYTES);
            long structs = opensMatch | closesMatch;
            int quoteIdx = -1;
            long mask = structs;
            if (quotes != 0) {
                quoteIdx = SwarUtil.getIndex(quotes);
                mask = quoteIdx == 0 ? 0 : structs & ((1L << (quoteIdx << 3)) - 1);
            }
            if (mask != 0) {
                long opens = mask & opensMatch;
                int opened = Long.bitCount(opens);
                int closed = Long.bitCount(mask) - opened;
                if (depth > closed && depth + opened <= JqValues.MAX_PARSE_DEPTH) {
                    depth += opened - closed;
                } else {
                    long s = mask;
                    while (s != 0) {
                        int bit = Long.numberOfTrailingZeros(s);
                        s &= s - 1;
                        if ((opens & (1L << bit)) != 0) {
                            if (++depth > JqValues.MAX_PARSE_DEPTH) return FALLBACK;
                        } else if (--depth == 0) {
                            return p + (bit >>> 3) + 1;
                        }
                    }
                }
            }
            if (quotes == 0) {
                p += 8;
            } else {
                int after = skipString(d, p + quoteIdx, end);
                if (after < 0) return FALLBACK;
                p = after;
            }
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') {
                p = skipString(d, p, end);
                if (p < 0) return FALLBACK;
                continue;
            }
            if (b == '{' || b == '[') {
                if (++depth > JqValues.MAX_PARSE_DEPTH) return FALLBACK;
            } else if (b == '}' || b == ']') {
                if (--depth == 0) return p + 1;
            }
            p++;
        }
        return FALLBACK;
    }

    /** Skip any JSON value starting at or after {@code pos}. */
    static int skipValue(byte[] d, int pos, int end, JsonByteSkipKernel kernel) {
        int p = skipWs(d, pos, end);
        if (p >= end) return FALLBACK;
        byte b = d[p];
        if (b == '"') return skipString(d, p, end);
        if (b == '{' || b == '[') return skipContainer(d, p, end, kernel);
        int start = p;
        while (p < end) {
            byte c = d[p];
            if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                return p > start ? p : FALLBACK;
            }
            p++;
        }
        return p > start ? p : FALLBACK;
    }

    static int skipLeadingWsAndBom(byte[] d, int offset, int end) {
        int p = skipWs(d, offset, end);
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            p = skipWs(d, p + 3, end);
        }
        return p;
    }

    static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    /**
     * Navigate optional prefix steps to an array, then filter elements with a
     * constant comparison predicate ({@code select(<pred> <op> <const>)}) and
     * emit the matched elements through either identity, a tail field/index
     * chain, or a flat object projection. Rejected elements are skipped
     * structurally via {@code VectorByteSkipKernel} without materializing;
     * string equality predicates compare raw wire bytes directly when
     * unescaped, avoiding even predicate {@code JqString} allocation.
     */
    static JqValue extractCollectSelect(byte[] bytes, int offset, int length,
                                        byte[][] prefixFields, int[] prefixIndices,
                                        byte[][] predFields, int[] predIndices,
                                        int predOp, JqValue predConst, byte[] predStringBytes,
                                        byte[][] tailFields, int[] tailIndices,
                                        String[] outKeys, byte[][] srcFields) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null; // NOT_FOUND or FALLBACK -> exact empty/error semantics
        }
        if (pos >= end || bytes[pos] != '[') return null;

        int p = skipWs(bytes, pos + 1, end);
        if (p >= end) return null;
        if (bytes[p] == ']') return JqArray.EMPTY;

        boolean emptyPred = predFields.length == 0;
        boolean singlePredField = predFields.length == 1 && predFields[0] != null;
        byte[] predField0 = singlePredField ? predFields[0] : null;
        boolean singleTailField = tailFields != null && tailFields.length == 1 && tailFields[0] != null;
        byte[] tailField0 = singleTailField ? tailFields[0] : null;
        boolean stringEqOp = predStringBytes != null && (predOp == 0 || predOp == 1);

        var builder = JqArray.arrayBuilder(16);
        var reader = new JqValues.JsonByteReader(bytes, p, end);

        while (true) {
            int predPos;
            if (emptyPred) {
                predPos = p;
            } else if (isNullLiteral(bytes, p, end)) {
                predPos = NOT_FOUND;
            } else if (singlePredField && bytes[p] == '{') {
                predPos = findFieldValue(bytes, p, end, predField0, kernel);
                if (predPos == FALLBACK) return null;
            } else if (bytes[p] == '{' || bytes[p] == '[') {
                predPos = navigateChain(bytes, p, end, predFields, predIndices, kernel);
                if (predPos == FALLBACK) return null;
            } else {
                return null; // scalar indexed by field/index -> exact error via fallback
            }

            boolean matched;
            int skipResume = -1;
            JqValue parsedElem = null;
            int parsedElemEnd = -1;

            if (predPos == NOT_FOUND) {
                matched = evalComparison(JqNull.NULL, predOp, predConst);
            } else if (predOp == 6 || predOp == 7) {
                byte lead = bytes[predPos];
                boolean truthy;
                if (lead == 'f' && isFalseLiteral(bytes, predPos, end)) {
                    truthy = false;
                    if (singlePredField && bytes[p] == '{') skipResume = predPos + 5;
                    else if (emptyPred) parsedElemEnd = predPos + 5;
                } else if (lead == 'n' && isNullLiteral(bytes, predPos, end)) {
                    truthy = false;
                    if (singlePredField && bytes[p] == '{') skipResume = predPos + 4;
                    else if (emptyPred) parsedElemEnd = predPos + 4;
                } else if (lead == 't' && isTrueLiteral(bytes, predPos, end)) {
                    truthy = true;
                    if (singlePredField && bytes[p] == '{') skipResume = predPos + 4;
                    else if (emptyPred) parsedElemEnd = predPos + 4;
                } else if (lead == '"' || lead == '{' || lead == '[' || lead == '-'
                        || (lead >= '0' && lead <= '9')) {
                    truthy = true;
                } else {
                    return null;
                }
                matched = (predOp == 6) == truthy;
            } else if (stringEqOp) {
                byte lead = bytes[predPos];
                if (lead == '"') {
                    int afterQuote = skipUnescapedKey(bytes, predPos, end);
                    if (afterQuote >= 0) {
                        int rawLen = (afterQuote - 1) - (predPos + 1);
                        boolean eq = rawLen == predStringBytes.length
                                && Arrays.equals(bytes, predPos + 1, predPos + 1 + rawLen,
                                        predStringBytes, 0, rawLen);
                        matched = (predOp == 0) == eq;
                        if (singlePredField && bytes[p] == '{') skipResume = afterQuote;
                        else if (emptyPred) parsedElemEnd = afterQuote;
                    } else {
                        // Escaped wire string: decode just this value for exact equality.
                        reader.pos = predPos;
                        JqValue pv = JqValues.parseValueBytes(reader, 0);
                        matched = evalComparison(pv, predOp, predConst);
                        if (singlePredField && bytes[p] == '{') skipResume = reader.pos;
                        else if (emptyPred) { parsedElem = pv; parsedElemEnd = reader.pos; }
                    }
                } else if (lead == '{' || lead == '[' || lead == '-'
                        || (lead >= '0' && lead <= '9')
                        || (lead == 't' && isTrueLiteral(bytes, predPos, end))
                        || (lead == 'f' && isFalseLiteral(bytes, predPos, end))
                        || (lead == 'n' && isNullLiteral(bytes, predPos, end))) {
                    // Valid non-string JSON value can never equal a JqString.
                    matched = (predOp == 1);
                } else {
                    return null; // unusual/malformed token -> fallback
                }
            } else {
                reader.pos = predPos;
                JqValue pv = JqValues.parseValueBytes(reader, 0);
                matched = evalComparison(pv, predOp, predConst);
                if (singlePredField && bytes[p] == '{') skipResume = reader.pos;
                else if (emptyPred) { parsedElem = pv; parsedElemEnd = reader.pos; }
            }

            if (!matched) {
                if (skipResume >= 0) {
                    p = skipToContainerEnd(bytes, skipResume, end, kernel);
                } else if (parsedElemEnd >= 0) {
                    p = parsedElemEnd;
                } else if (bytes[p] == '{' || bytes[p] == '[') {
                    p = skipContainer(bytes, p, end, kernel);
                } else {
                    p = skipValue(bytes, p, end, kernel);
                }
                if (p < 0) return null;
            } else if (outKeys != null) {
                if (isNullLiteral(bytes, p, end)) {
                    builder.add(extractObjectAt(bytes, p, end, kernel, outKeys, srcFields));
                    p += 4;
                } else if (bytes[p] == '{') {
                    JqObject obj = extractObjectAt(bytes, p, end, kernel, outKeys, srcFields);
                    if (obj == null) return null;
                    builder.add(obj);
                    p = skipContainer(bytes, p, end, kernel);
                    if (p < 0) return null;
                } else {
                    return null;
                }
            } else if (tailFields != null) {
                if (isNullLiteral(bytes, p, end)) {
                    builder.add(JqNull.NULL);
                    p += 4;
                } else if (singleTailField && bytes[p] == '{') {
                    int valPos = findFieldValue(bytes, p, end, tailField0, kernel);
                    if (valPos == FALLBACK) return null;
                    if (valPos == NOT_FOUND) {
                        builder.add(JqNull.NULL);
                        p = skipContainer(bytes, p, end, kernel);
                    } else {
                        reader.pos = valPos;
                        builder.add(JqValues.parseValueBytes(reader, 0));
                        p = skipToContainerEnd(bytes, reader.pos, end, kernel);
                    }
                    if (p < 0) return null;
                } else if (bytes[p] == '{' || bytes[p] == '[') {
                    int valPos = navigateChain(bytes, p, end, tailFields, tailIndices, kernel);
                    if (valPos == FALLBACK) return null;
                    if (valPos == NOT_FOUND) {
                        builder.add(JqNull.NULL);
                    } else {
                        reader.pos = valPos;
                        builder.add(JqValues.parseValueBytes(reader, 0));
                    }
                    p = skipContainer(bytes, p, end, kernel);
                    if (p < 0) return null;
                } else {
                    return null;
                }
            } else if (parsedElem != null) {
                builder.add(parsedElem);
                p = parsedElemEnd;
            } else {
                reader.pos = p;
                builder.add(JqValues.parseValueBytes(reader, 0));
                p = reader.pos;
            }

            p = skipWs(bytes, p, end);
            if (p >= end) return null;
            byte sep = bytes[p];
            if (sep == ']') {
                return builder.build();
            }
            if (sep != ',') return null;
            p = skipWs(bytes, p + 1, end);
            if (p >= end || bytes[p] == ']') return null; // trailing comma: lenient semantics differ
        }
    }

    /**
     * Streaming array reduction over raw UTF-8 JSON bytes without building an
     * intermediate {@link JqArray}: supports {@code add} (0), {@code min} (1),
     * {@code max} (2), and filtered {@code length} (3) with optional
     * {@code select} predicate ({@code predOp >= 0}) and optional per-element
     * tail chain.
     */
    static JqValue extractCollectReduce(byte[] bytes, int offset, int length,
                                        byte[][] prefixFields, int[] prefixIndices,
                                        byte[][] predFields, int[] predIndices,
                                        int predOp, JqValue predConst, byte[] predStringBytes,
                                        byte[][] tailFields, int[] tailIndices,
                                        int reduceOp) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null;
        }
        if (pos >= end || bytes[pos] != '[') return null;

        int p = skipWs(bytes, pos + 1, end);
        if (p >= end) return null;
        if (bytes[p] == ']') return reduceOp == 3 ? JqNumber.of(0) : JqNull.NULL;

        boolean hasPred = predOp >= 0;
        boolean emptyPred = hasPred && predFields.length == 0;
        boolean singlePredField = hasPred && predFields.length == 1 && predFields[0] != null;
        byte[] predField0 = singlePredField ? predFields[0] : null;
        boolean hasTail = tailFields != null && tailFields.length > 0;
        boolean singleTailField = hasTail && tailFields.length == 1 && tailFields[0] != null;
        byte[] tailField0 = singleTailField ? tailFields[0] : null;
        boolean stringEqOp = hasPred && predStringBytes != null && (predOp == 0 || predOp == 1);

        var reader = new JqValues.JsonByteReader(bytes, p, end);
        int matchCount = 0;
        JqValue acc = null;
        long longAcc = 0;
        boolean hasLong = false;
        StringBuilder strAcc = null;

        while (true) {
            boolean matched = true;
            int skipResume = -1;
            JqValue parsedElem = null;
            int parsedElemEnd = -1;

            if (hasPred) {
                int predPos;
                if (emptyPred) {
                    predPos = p;
                } else if (isNullLiteral(bytes, p, end)) {
                    predPos = NOT_FOUND;
                } else if (singlePredField && bytes[p] == '{') {
                    predPos = findFieldValue(bytes, p, end, predField0, kernel);
                    if (predPos == FALLBACK) return null;
                } else if (bytes[p] == '{' || bytes[p] == '[') {
                    predPos = navigateChain(bytes, p, end, predFields, predIndices, kernel);
                    if (predPos == FALLBACK) return null;
                } else {
                    return null;
                }

                if (predPos == NOT_FOUND) {
                    matched = evalComparison(JqNull.NULL, predOp, predConst);
                } else if (predOp == 6 || predOp == 7) {
                    byte lead = bytes[predPos];
                    boolean truthy;
                    if (lead == 'f' && isFalseLiteral(bytes, predPos, end)) {
                        truthy = false;
                        if (singlePredField && bytes[p] == '{') skipResume = predPos + 5;
                        else if (emptyPred) parsedElemEnd = predPos + 5;
                    } else if (lead == 'n' && isNullLiteral(bytes, predPos, end)) {
                        truthy = false;
                        if (singlePredField && bytes[p] == '{') skipResume = predPos + 4;
                        else if (emptyPred) parsedElemEnd = predPos + 4;
                    } else if (lead == 't' && isTrueLiteral(bytes, predPos, end)) {
                        truthy = true;
                        if (singlePredField && bytes[p] == '{') skipResume = predPos + 4;
                        else if (emptyPred) parsedElemEnd = predPos + 4;
                    } else if (lead == '"' || lead == '{' || lead == '[' || lead == '-'
                            || (lead >= '0' && lead <= '9')) {
                        truthy = true;
                    } else {
                        return null;
                    }
                    matched = (predOp == 6) == truthy;
                } else if (stringEqOp) {
                    byte lead = bytes[predPos];
                    if (lead == '"') {
                        int afterQuote = skipUnescapedKey(bytes, predPos, end);
                        if (afterQuote >= 0) {
                            int rawLen = (afterQuote - 1) - (predPos + 1);
                            boolean eq = rawLen == predStringBytes.length
                                    && Arrays.equals(bytes, predPos + 1, predPos + 1 + rawLen,
                                            predStringBytes, 0, rawLen);
                            matched = (predOp == 0) == eq;
                            if (singlePredField && bytes[p] == '{') skipResume = afterQuote;
                            else if (emptyPred) parsedElemEnd = afterQuote;
                        } else {
                            reader.pos = predPos;
                            JqValue pv = JqValues.parseValueBytes(reader, 0);
                            matched = evalComparison(pv, predOp, predConst);
                            if (singlePredField && bytes[p] == '{') skipResume = reader.pos;
                            else if (emptyPred) { parsedElem = pv; parsedElemEnd = reader.pos; }
                        }
                    } else if (lead == '{' || lead == '[' || lead == '-'
                            || (lead >= '0' && lead <= '9')
                            || (lead == 't' && isTrueLiteral(bytes, predPos, end))
                            || (lead == 'f' && isFalseLiteral(bytes, predPos, end))
                            || (lead == 'n' && isNullLiteral(bytes, predPos, end))) {
                        matched = (predOp == 1);
                    } else {
                        return null;
                    }
                } else {
                    reader.pos = predPos;
                    JqValue pv = JqValues.parseValueBytes(reader, 0);
                    matched = evalComparison(pv, predOp, predConst);
                    if (singlePredField && bytes[p] == '{') skipResume = reader.pos;
                    else if (emptyPred) { parsedElem = pv; parsedElemEnd = reader.pos; }
                }
            }

            if (!matched || reduceOp == 3) {
                if (matched) matchCount++;
                if (skipResume >= 0) {
                    p = skipToContainerEnd(bytes, skipResume, end, kernel);
                } else if (parsedElemEnd >= 0) {
                    p = parsedElemEnd;
                } else if (bytes[p] == '{' || bytes[p] == '[') {
                    p = skipContainer(bytes, p, end, kernel);
                } else {
                    p = skipValue(bytes, p, end, kernel);
                }
                if (p < 0) return null;
            } else {
                JqValue val;
                if (hasTail) {
                    if (isNullLiteral(bytes, p, end)) {
                        val = JqNull.NULL;
                        p += 4;
                    } else if (singleTailField && bytes[p] == '{') {
                        int valPos = findFieldValue(bytes, p, end, tailField0, kernel);
                        if (valPos == FALLBACK) return null;
                        if (valPos == NOT_FOUND) {
                            val = JqNull.NULL;
                            p = skipContainer(bytes, p, end, kernel);
                        } else {
                            reader.pos = valPos;
                            val = JqValues.parseValueBytes(reader, 0);
                            p = skipToContainerEnd(bytes, reader.pos, end, kernel);
                        }
                        if (p < 0) return null;
                    } else if (bytes[p] == '{' || bytes[p] == '[') {
                        int valPos = navigateChain(bytes, p, end, tailFields, tailIndices, kernel);
                        if (valPos == FALLBACK) return null;
                        if (valPos == NOT_FOUND) {
                            val = JqNull.NULL;
                        } else {
                            reader.pos = valPos;
                            val = JqValues.parseValueBytes(reader, 0);
                        }
                        p = skipContainer(bytes, p, end, kernel);
                        if (p < 0) return null;
                    } else {
                        return null;
                    }
                } else if (parsedElem != null) {
                    val = parsedElem;
                    p = parsedElemEnd;
                } else {
                    reader.pos = p;
                    val = JqValues.parseValueBytes(reader, 0);
                    p = reader.pos;
                }

                if (reduceOp == 0) {
                    if (val instanceof JqNull) {
                        if (!hasLong && acc == null) acc = JqNull.NULL;
                    } else if (val instanceof JqNumber n && n.isLongBacked()
                            && (hasLong || acc == null || acc instanceof JqNull)) {
                        long v = n.longValue();
                        if (!hasLong) {
                            longAcc = v;
                            hasLong = true;
                            acc = null;
                        } else {
                            long sum = longAcc + v;
                            if (((longAcc ^ sum) & (v ^ sum)) < 0) {
                                acc = JqNumber.of(longAcc).add(n);
                                hasLong = false;
                            } else {
                                longAcc = sum;
                            }
                        }
                    } else {
                        if (hasLong) {
                            acc = JqNumber.of(longAcc);
                            hasLong = false;
                        }
                        if (acc == null || acc instanceof JqNull) {
                            acc = val;
                        } else if (acc instanceof JqNumber a && val instanceof JqNumber b) {
                            acc = a.add(b);
                        } else if (strAcc != null && val instanceof JqString s) {
                            strAcc.append(s.stringValue());
                        } else if (acc instanceof JqString a && val instanceof JqString b) {
                            strAcc = new StringBuilder(a.stringValue().length() + b.stringValue().length() + 32);
                            strAcc.append(a.stringValue()).append(b.stringValue());
                        } else {
                            return null; // array/object merge or type error -> exact VM behavior
                        }
                    }
                } else if (reduceOp == 1) {
                    if (acc == null || val.compareTo(acc) < 0) acc = val;
                } else {
                    if (acc == null || val.compareTo(acc) > 0) acc = val;
                }
            }

            p = skipWs(bytes, p, end);
            if (p >= end) return null;
            byte sep = bytes[p];
            if (sep == ']') {
                if (reduceOp == 3) return JqNumber.of(matchCount);
                if (hasLong) return JqNumber.of(longAcc);
                if (strAcc != null) return JqString.of(strAcc.toString());
                return acc != null ? acc : JqNull.NULL;
            }
            if (sep != ',') return null;
            p = skipWs(bytes, p + 1, end);
            if (p >= end || bytes[p] == ']') return null;
        }
    }

    private static boolean evalComparison(JqValue actual, int op, JqValue expected) {
        return switch (op) {
            case 0 -> actual.equals(expected);
            case 1 -> !actual.equals(expected);
            case 2 -> actual.compareTo(expected) < 0;
            case 3 -> actual.compareTo(expected) <= 0;
            case 4 -> actual.compareTo(expected) > 0;
            case 5 -> actual.compareTo(expected) >= 0;
            case 6 -> actual.isTruthy();
            case 7 -> !actual.isTruthy();
            default -> false;
        };
    }

    /**
     * Navigate optional prefix steps, then return the jq {@code type} name
     * of the target by inspecting its leading byte — zero allocation and no
     * materialization of the target container or string. Missing prefix
     * targets evaluate to {@code "null"}. Unusual lenient spellings (e.g.
     * {@code NaN}/{@code Infinity}) or malformed starts decline to fallback.
     */
    static JqValue extractType(byte[] bytes, int offset, int length,
                               byte[][] prefixFields, int[] prefixIndices) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos == FALLBACK) return null;
            if (pos == NOT_FOUND) return TYPE_NULL;
        }
        if (pos >= end) return null;
        int p = skipWs(bytes, pos, end);
        if (p >= end) return null;
        byte b = bytes[p];
        return switch (b) {
            case '{' -> TYPE_OBJECT;
            case '[' -> TYPE_ARRAY;
            case '"' -> TYPE_STRING;
            case 't' -> isTrueLiteral(bytes, p, end) ? TYPE_BOOLEAN : null;
            case 'f' -> isFalseLiteral(bytes, p, end) ? TYPE_BOOLEAN : null;
            case 'n' -> isNullLiteral(bytes, p, end) ? TYPE_NULL : null;
            default -> (b == '-' || (b >= '0' && b <= '9')) ? TYPE_NUMBER : null;
        };
    }

    /**
     * Navigate optional prefix steps, then test {@code has("k")} on an object
     * or {@code has(i)} on an array without materializing any value: stops at
     * the first matching key or array slot. Null targets, type mismatches
     * (e.g. {@code has("k")} on an array or scalar), escaped wire keys, and
     * trailing commas decline so the VM path produces exact results/errors.
     */
    static JqValue extractHas(byte[] bytes, int offset, int length,
                              byte[][] prefixFields, int[] prefixIndices,
                              byte[] targetKey, int targetIndex) {
        int end = offset + length;
        int pos = skipLeadingWsAndBom(bytes, offset, end);
        if (pos >= end) return null;
        JsonByteSkipKernel kernel = resolveKernel();

        if (prefixFields.length > 0) {
            pos = navigateChain(bytes, pos, end, prefixFields, prefixIndices, kernel);
            if (pos < 0) return null; // NOT_FOUND (null errors) or FALLBACK
        }
        if (pos >= end) return null;
        int p = skipWs(bytes, pos, end);
        if (p >= end) return null;
        if (targetKey != null) {
            if (bytes[p] != '{') return null;
            int found = findFieldValue(bytes, p, end, targetKey, kernel);
            if (found == FALLBACK) return null;
            return found >= 0 ? JqBoolean.TRUE : JqBoolean.FALSE;
        }
        if (bytes[p] != '[') return null;
        int found = findArrayElement(bytes, p, end, targetIndex, kernel);
        if (found == FALLBACK) return null;
        if (found >= 0 && bytes[found] == ']') return null; // trailing comma: lenient semantics differ
        return found >= 0 ? JqBoolean.TRUE : JqBoolean.FALSE;
    }

    static boolean isTrueLiteral(byte[] d, int p, int end) {
        if (p + 4 > end || SwarUtil.loadInt(d, p) != SwarUtil.TRUE_INT) {
            return false;
        }
        if (p + 4 == end) return true;
        byte next = d[p + 4];
        return next == ',' || next == '}' || next == ']'
                || next == ' ' || next == '\n' || next == '\r' || next == '\t';
    }

    static boolean isFalseLiteral(byte[] d, int p, int end) {
        if (p + 5 > end || SwarUtil.loadInt(d, p) != SwarUtil.FALS_INT || d[p + 4] != 'e') {
            return false;
        }
        if (p + 5 == end) return true;
        byte next = d[p + 5];
        return next == ',' || next == '}' || next == ']'
                || next == ' ' || next == '\n' || next == '\r' || next == '\t';
    }

    static boolean isNullLiteral(byte[] d, int p, int end) {
        if (p + 4 > end || SwarUtil.loadInt(d, p) != SwarUtil.NULL_INT) {
            return false;
        }
        if (p + 4 == end) return true;
        byte next = d[p + 4];
        return next == ',' || next == '}' || next == ']'
                || next == ' ' || next == '\n' || next == '\r' || next == '\t';
    }
}
