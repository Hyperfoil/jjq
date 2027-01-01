package io.hyperfoil.tools.jjq.value;

import java.util.Arrays;

import static io.hyperfoil.tools.jjq.value.JqDocument.*;

/**
 * Direct query executor over {@link JqDocument}'s primitive {@code long[]} tape
 * (Phase 2 of {@code JqDocument}).
 *
 * <p>Executes all nine {@code BytePathPlan} shapes without materializing
 * unvisited subtrees: container skips, container {@code length}, and array
 * {@code has(i)} run in O(1), and uniform object-array iterations
 * ({@code COLLECT_FIELD}, {@code COLLECT_SELECT}) cache the last-matched
 * tape-offset delta for O(1) key probing across uniform elements.</p>
 *
 * <p>Returns {@code null} on any unsupported shape, escaped wire key match,
 * or error-producing scalar operation so the caller falls back cleanly to
 * {@code apply(doc.toJqValue())}, guaranteeing 100% parity with the VM.</p>
 */
final class TapeNavigator {

    private static final int NOT_FOUND = -1;
    private static final int FALLBACK = -2;

    private static final JqString TYPE_NULL = JqString.of("null");
    private static final JqString TYPE_BOOLEAN = JqString.of("boolean");
    private static final JqString TYPE_NUMBER = JqString.of("number");
    private static final JqString TYPE_STRING = JqString.of("string");
    private static final JqString TYPE_ARRAY = JqString.of("array");
    private static final JqString TYPE_OBJECT = JqString.of("object");

    private TapeNavigator() {}

    static JqValue extractPath(JqDocument doc, byte[][] fieldSteps, int[] indexSteps) {
        int target = navigateChain(doc, 0, fieldSteps, indexSteps);
        if (target == FALLBACK) return null;
        if (target == NOT_FOUND) return JqNull.NULL;
        return doc.materialize(target);
    }

    static JqValue extractLength(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        int idx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (idx == FALLBACK) return null;
        if (idx == NOT_FOUND) return JqNumber.of(0);
        int resolved = deref(doc.tape, idx);
        long w = doc.tape[resolved];
        int tag = effectiveTag(doc.tape, resolved);
        return switch (tag) {
            case TAG_NULL -> JqNumber.of(0);
            case TAG_OBJECT, TAG_ARRAY -> JqNumber.of((int) ((w >>> 30) & MASK_30));
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON, TAG_STRING_ESC ->
                    JqNumber.of(doc.materialize(resolved).length());
            default -> null; // numbers (abs), booleans (error) -> VM semantics via fallback
        };
    }

    static JqValue extractKeys(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                               boolean sort) {
        int idx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (idx < 0) return null; // NOT_FOUND (null errors) or FALLBACK
        int resolved = deref(doc.tape, idx);
        long w = doc.tape[resolved];
        int tag = (int) (w >>> 60);
        if (tag == TAG_ARRAY) {
            if (!sort) return null; // keys_unsorted requires object input -> VM error
            int count = (int) ((w >>> 30) & MASK_30);
            if (count == 0) return JqArray.EMPTY;
            JqValue[] indices = new JqValue[count];
            for (int i = 0; i < count; i++) indices[i] = JqNumber.of(i);
            return JqArray.ofTrusted(indices);
        }
        if (tag == TAG_OBJECT) {
            int count = (int) ((w >>> 30) & MASK_30);
            if (count == 0) return JqArray.EMPTY;
            int endIdx = (int) (w & MASK_30);
            String[] keys = new String[count];
            JqValues.InternSlot[] l1 = JqValues.internL1();
            int out = 0;
            int i = resolved + 1;
            while (i < endIdx) {
                long kw = doc.tape[i];
                if ((int) (kw >>> 60) == TAG_SKIP) {
                    i = (int) (kw & MASK_30);
                    continue;
                }
                keys[out++] = doc.internKeyAt(i, l1);
                int valIdx = skip(doc.tape, i);
                i = skip(doc.tape, valIdx);
            }
            if (out != count) keys = Arrays.copyOf(keys, out);
            if (sort) Arrays.sort(keys);
            JqValue[] wrapped = new JqValue[keys.length];
            for (int k = 0; k < keys.length; k++) wrapped[k] = JqString.of(keys[k]);
            return JqArray.ofTrusted(wrapped);
        }
        return null;
    }

    static JqValue extractType(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        int idx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (idx == FALLBACK) return null;
        if (idx == NOT_FOUND) return TYPE_NULL;
        return switch (doc.typeAt(idx)) {
            case NULL -> TYPE_NULL;
            case BOOLEAN -> TYPE_BOOLEAN;
            case NUMBER -> TYPE_NUMBER;
            case STRING -> TYPE_STRING;
            case ARRAY -> TYPE_ARRAY;
            case OBJECT -> TYPE_OBJECT;
        };
    }

    static JqValue extractHas(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                              byte[] targetKey, int targetIndex) {
        int idx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (idx < 0) return null;
        int resolved = deref(doc.tape, idx);
        long w = doc.tape[resolved];
        int tag = (int) (w >>> 60);
        if (targetKey != null) {
            if (tag != TAG_OBJECT) return null;
            int found = findField(doc, resolved, targetKey);
            if (found == FALLBACK) return null;
            return found >= 0 ? JqBoolean.TRUE : JqBoolean.FALSE;
        }
        if (tag != TAG_ARRAY) return null;
        int count = (int) ((w >>> 30) & MASK_30);
        return targetIndex < count ? JqBoolean.TRUE : JqBoolean.FALSE;
    }

    static JqValue extractObjectFields(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                       String[] outKeys, byte[][] srcFields) {
        int idx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (idx == FALLBACK) return null;
        if (idx == NOT_FOUND) return allNullObject(outKeys);
        var reader = new JqValues.JsonByteReader(doc.data, doc.sourceOffset, doc.sourceOffset + doc.sourceLength);
        return projectObjectAt(doc, reader, idx, outKeys, srcFields);
    }

    static JqValue extractCollectField(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                       byte[][] tailFields, int[] tailIndices) {
        int arrIdx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (arrIdx < 0) return null;
        arrIdx = deref(doc.tape, arrIdx);
        long header = doc.tape[arrIdx];
        if ((int) (header >>> 60) != TAG_ARRAY) return null;
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return JqArray.EMPTY;
        int endIdx = (int) (header & MASK_30);

        boolean singleField = tailFields.length == 1 && tailFields[0] != null;
        byte[] field0 = singleField ? tailFields[0] : null;
        var builder = JqArray.arrayBuilder(count);
        var reader = new JqValues.JsonByteReader(doc.data, doc.sourceOffset, doc.sourceOffset + doc.sourceLength);
        final long[] tape = doc.tape;
        int cachedDelta = -1;
        int out = 0;
        int i = arrIdx + 1;
        while (i < endIdx) {
            int elemIdx = deref(tape, i);
            int tag = effectiveTag(tape, elemIdx);
            if (tag == TAG_NULL) {
                builder.setUnchecked(out++, JqNull.NULL);
            } else if (singleField && tag == TAG_OBJECT) {
                int valIdx = findFieldCached(doc, elemIdx, field0, cachedDelta);
                if (valIdx == FALLBACK) return null;
                if (valIdx >= 0) {
                    cachedDelta = (valIdx - 1) - elemIdx;
                    builder.setUnchecked(out++, doc.materialize(reader, valIdx));
                } else {
                    builder.setUnchecked(out++, JqNull.NULL);
                }
            } else if (tag == TAG_OBJECT || tag == TAG_ARRAY) {
                int valIdx = navigateChain(doc, elemIdx, tailFields, tailIndices);
                if (valIdx == FALLBACK) return null;
                builder.setUnchecked(out++, valIdx >= 0 ? doc.materialize(reader, valIdx) : JqNull.NULL);
            } else {
                return null;
            }
            i = skip(tape, i);
        }
        return builder.build(out);
    }

    static JqValue extractCollectObject(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                        String[] outKeys, byte[][] srcFields) {
        int arrIdx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (arrIdx < 0) return null;
        arrIdx = deref(doc.tape, arrIdx);
        long header = doc.tape[arrIdx];
        if ((int) (header >>> 60) != TAG_ARRAY) return null;
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return JqArray.EMPTY;
        int endIdx = (int) (header & MASK_30);

        var builder = JqArray.arrayBuilder(count);
        var reader = new JqValues.JsonByteReader(doc.data, doc.sourceOffset, doc.sourceOffset + doc.sourceLength);
        final long[] tape = doc.tape;
        int out = 0;
        int i = arrIdx + 1;
        while (i < endIdx) {
            JqObject proj = projectObjectAt(doc, reader, i, outKeys, srcFields);
            if (proj == null) return null;
            builder.setUnchecked(out++, proj);
            i = skip(tape, i);
        }
        return builder.build(out);
    }

    static JqValue extractCollectSelect(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                        byte[][] predFields, int[] predIndices,
                                        int predOp, JqValue predConst, byte[] predStringBytes,
                                        byte[][] tailFields, int[] tailIndices,
                                        String[] outKeys, byte[][] srcFields) {
        int arrIdx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (arrIdx < 0) return null;
        arrIdx = deref(doc.tape, arrIdx);
        long header = doc.tape[arrIdx];
        if ((int) (header >>> 60) != TAG_ARRAY) return null;
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return JqArray.EMPTY;
        int endIdx = (int) (header & MASK_30);

        boolean emptyPred = predFields.length == 0;
        boolean singlePredField = predFields.length == 1 && predFields[0] != null;
        byte[] predField0 = singlePredField ? predFields[0] : null;
        boolean singleTailField = tailFields != null && tailFields.length == 1 && tailFields[0] != null;
        byte[] tailField0 = singleTailField ? tailFields[0] : null;
        boolean stringEqOp = predStringBytes != null && (predOp == 0 || predOp == 1);

        var builder = JqArray.arrayBuilder(Math.min(count, 16));
        var reader = new JqValues.JsonByteReader(doc.data, doc.sourceOffset, doc.sourceOffset + doc.sourceLength);
        final long[] tape = doc.tape;
        final byte[] data = doc.data;
        int cachedPredDelta = -1;
        int cachedTailDelta = -1;

        int i = arrIdx + 1;
        while (i < endIdx) {
            int elemIdx = deref(tape, i);
            int elemTag = effectiveTag(tape, elemIdx);

            int predIdx;
            if (emptyPred) {
                predIdx = elemIdx;
            } else if (elemTag == TAG_NULL) {
                predIdx = NOT_FOUND;
            } else if (singlePredField && elemTag == TAG_OBJECT) {
                predIdx = findFieldCached(doc, elemIdx, predField0, cachedPredDelta);
                if (predIdx == FALLBACK) return null;
                if (predIdx >= 0) cachedPredDelta = (predIdx - 1) - elemIdx;
            } else if (elemTag == TAG_OBJECT || elemTag == TAG_ARRAY) {
                predIdx = navigateChain(doc, elemIdx, predFields, predIndices);
                if (predIdx == FALLBACK) return null;
            } else {
                return null;
            }

            boolean matched;
            JqValue parsedElem = null;
            if (predIdx == NOT_FOUND) {
                matched = evalComparison(JqNull.NULL, predOp, predConst);
            } else if (predOp == 6 || predOp == 7) {
                int pTag = effectiveTag(tape, deref(tape, predIdx));
                boolean truthy = (pTag != TAG_NULL && pTag != TAG_FALSE);
                matched = (predOp == 6) == truthy;
            } else if (stringEqOp) {
                int pRes = deref(tape, predIdx);
                int pTag = effectiveTag(tape, pRes);
                if (pTag == TAG_STRING_CLEAN) {
                    int s = rangeStart(tape, pRes);
                    int l = rangeLen(tape, pRes);
                    boolean eq = l == predStringBytes.length
                            && Arrays.equals(data, s, s + l, predStringBytes, 0, l);
                    matched = (predOp == 0) == eq;
                } else if (pTag == TAG_STRING_ESC || pTag == TAG_STRING_ESC_CANON) {
                    JqValue pv = doc.materialize(reader, pRes);
                    matched = evalComparison(pv, predOp, predConst);
                    if (emptyPred) parsedElem = pv;
                } else {
                    matched = (predOp == 1);
                }
            } else {
                JqValue pv = doc.materialize(reader, predIdx);
                matched = evalComparison(pv, predOp, predConst);
                if (emptyPred) parsedElem = pv;
            }

            if (matched) {
                if (outKeys != null) {
                    JqObject proj = projectObjectAt(doc, reader, elemIdx, outKeys, srcFields);
                    if (proj == null) return null;
                    builder.add(proj);
                } else if (tailFields != null) {
                    if (elemTag == TAG_NULL) {
                        builder.add(JqNull.NULL);
                    } else if (singleTailField && elemTag == TAG_OBJECT) {
                        int valIdx = findFieldCached(doc, elemIdx, tailField0, cachedTailDelta);
                        if (valIdx == FALLBACK) return null;
                        if (valIdx >= 0) {
                            cachedTailDelta = (valIdx - 1) - elemIdx;
                            builder.add(doc.materialize(reader, valIdx));
                        } else {
                            builder.add(JqNull.NULL);
                        }
                    } else if (elemTag == TAG_OBJECT || elemTag == TAG_ARRAY) {
                        int valIdx = navigateChain(doc, elemIdx, tailFields, tailIndices);
                        if (valIdx == FALLBACK) return null;
                        builder.add(valIdx >= 0 ? doc.materialize(reader, valIdx) : JqNull.NULL);
                    } else {
                        return null;
                    }
                } else {
                    builder.add(parsedElem != null ? parsedElem : doc.materialize(reader, elemIdx));
                }
            }

            i = skip(tape, i);
        }
        return builder.build();
    }

    static JqValue extractCollectReduce(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                        byte[][] predFields, int[] predIndices,
                                        int predOp, JqValue predConst, byte[] predStringBytes,
                                        byte[][] tailFields, int[] tailIndices,
                                        int reduceOp) {
        int arrIdx = prefixFields.length > 0 ? navigateChain(doc, 0, prefixFields, prefixIndices) : 0;
        if (arrIdx < 0) return null;
        arrIdx = deref(doc.tape, arrIdx);
        long header = doc.tape[arrIdx];
        if ((int) (header >>> 60) != TAG_ARRAY) return null;
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return reduceOp == 3 ? JqNumber.of(0) : JqNull.NULL;
        int endIdx = (int) (header & MASK_30);

        boolean hasPred = predOp >= 0;
        boolean emptyPred = hasPred && predFields.length == 0;
        boolean singlePredField = hasPred && predFields.length == 1 && predFields[0] != null;
        byte[] predField0 = singlePredField ? predFields[0] : null;
        boolean hasTail = tailFields != null && tailFields.length > 0;
        boolean singleTailField = hasTail && tailFields.length == 1 && tailFields[0] != null;
        byte[] tailField0 = singleTailField ? tailFields[0] : null;
        boolean stringEqOp = hasPred && predStringBytes != null && (predOp == 0 || predOp == 1);

        var reader = new JqValues.JsonByteReader(doc.data, doc.sourceOffset, doc.sourceOffset + doc.sourceLength);
        final long[] tape = doc.tape;
        final byte[] data = doc.data;
        int cachedPredDelta = -1;
        int cachedTailDelta = -1;
        int matchCount = 0;
        JqValue acc = null;
        long longAcc = 0;
        boolean hasLong = false;
        StringBuilder strAcc = null;

        int i = arrIdx + 1;
        while (i < endIdx) {
            int elemIdx = deref(tape, i);
            int elemTag = effectiveTag(tape, elemIdx);

            boolean matched = true;
            JqValue parsedElem = null;
            if (hasPred) {
                int predIdx;
                if (emptyPred) {
                    predIdx = elemIdx;
                } else if (elemTag == TAG_NULL) {
                    predIdx = NOT_FOUND;
                } else if (singlePredField && elemTag == TAG_OBJECT) {
                    predIdx = findFieldCached(doc, elemIdx, predField0, cachedPredDelta);
                    if (predIdx == FALLBACK) return null;
                    if (predIdx >= 0) cachedPredDelta = (predIdx - 1) - elemIdx;
                } else if (elemTag == TAG_OBJECT || elemTag == TAG_ARRAY) {
                    predIdx = navigateChain(doc, elemIdx, predFields, predIndices);
                    if (predIdx == FALLBACK) return null;
                } else {
                    return null;
                }

                if (predIdx == NOT_FOUND) {
                    matched = evalComparison(JqNull.NULL, predOp, predConst);
                } else if (predOp == 6 || predOp == 7) {
                    int pTag = effectiveTag(tape, deref(tape, predIdx));
                    boolean truthy = (pTag != TAG_NULL && pTag != TAG_FALSE);
                    matched = (predOp == 6) == truthy;
                } else if (stringEqOp) {
                    int pRes = deref(tape, predIdx);
                    int pTag = effectiveTag(tape, pRes);
                    if (pTag == TAG_STRING_CLEAN) {
                        int s = rangeStart(tape, pRes);
                        int l = rangeLen(tape, pRes);
                        boolean eq = l == predStringBytes.length
                                && Arrays.equals(data, s, s + l, predStringBytes, 0, l);
                        matched = (predOp == 0) == eq;
                    } else if (pTag == TAG_STRING_ESC || pTag == TAG_STRING_ESC_CANON) {
                        JqValue pv = doc.materialize(reader, pRes);
                        matched = evalComparison(pv, predOp, predConst);
                        if (emptyPred) parsedElem = pv;
                    } else {
                        matched = (predOp == 1);
                    }
                } else {
                    JqValue pv = doc.materialize(reader, predIdx);
                    matched = evalComparison(pv, predOp, predConst);
                    if (emptyPred) parsedElem = pv;
                }
            }

            if (matched) {
                if (reduceOp == 3) {
                    matchCount++;
                } else {
                    int targetIdx = NOT_FOUND;
                    JqValue val = null;
                    if (hasTail) {
                        if (elemTag == TAG_NULL) {
                            val = JqNull.NULL;
                        } else if (singleTailField && elemTag == TAG_OBJECT) {
                            int valIdx = findFieldCached(doc, elemIdx, tailField0, cachedTailDelta);
                            if (valIdx == FALLBACK) return null;
                            if (valIdx >= 0) {
                                cachedTailDelta = (valIdx - 1) - elemIdx;
                                targetIdx = valIdx;
                            } else {
                                val = JqNull.NULL;
                            }
                        } else if (elemTag == TAG_OBJECT || elemTag == TAG_ARRAY) {
                            int valIdx = navigateChain(doc, elemIdx, tailFields, tailIndices);
                            if (valIdx == FALLBACK) return null;
                            if (valIdx >= 0) targetIdx = valIdx;
                            else val = JqNull.NULL;
                        } else {
                            return null;
                        }
                    } else if (parsedElem != null) {
                        val = parsedElem;
                    } else {
                        targetIdx = elemIdx;
                    }

                    // Zero-allocation primitive long fast path for integer ADD on tape
                    if (reduceOp == 0 && val == null && (hasLong || acc == null || acc instanceof JqNull)) {
                        int res = deref(tape, targetIdx);
                        long tw = tape[res];
                        int tTag = (int) (tw >>> 60);
                        if (tTag == TAG_NUMBER_CANON || tTag == TAG_NUMBER) {
                            int s = (int) ((tw >>> 29) & MASK_31);
                            int l = (int) (tw & MASK_29);
                            long parsed = tryParseShortLong(data, s, l);
                            if (parsed != Long.MIN_VALUE) {
                                if (!hasLong) {
                                    longAcc = parsed;
                                    hasLong = true;
                                    acc = null;
                                } else {
                                    long sum = longAcc + parsed;
                                    if (((longAcc ^ sum) & (parsed ^ sum)) < 0) {
                                        acc = JqNumber.of(longAcc).add(JqNumber.of(parsed));
                                        hasLong = false;
                                    } else {
                                        longAcc = sum;
                                    }
                                }
                                i = skip(tape, i);
                                continue;
                            }
                        }
                    }

                    if (val == null) val = doc.materialize(reader, targetIdx);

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
            }

            i = skip(tape, i);
        }

        if (reduceOp == 3) return JqNumber.of(matchCount);
        if (hasLong) return JqNumber.of(longAcc);
        if (strAcc != null) return JqString.of(strAcc.toString());
        return acc != null ? acc : JqNull.NULL;
    }

    /**
     * Fast-path exact parser for JSON integers with <= 18 digits (excluding
     * {@code -0}); returns {@code Long.MIN_VALUE} as a sentinel to decline
     * decimals, exponents, or >18-digit numbers to full {@code materialize}.
     */
    private static long tryParseShortLong(byte[] d, int start, int len) {
        if (len == 0 || len > 18) return Long.MIN_VALUE;
        int p = start;
        int end = start + len;
        boolean neg = false;
        if (d[p] == '-') {
            neg = true;
            p++;
            if (p >= end || d[p] == '0') return Long.MIN_VALUE; // decline -0 / bare -
        }
        long acc = 0;
        while (p < end) {
            int digit = d[p++] - '0';
            if (digit < 0 || digit > 9) return Long.MIN_VALUE;
            acc = acc * 10 + digit;
        }
        return neg ? -acc : acc;
    }

    // ==================================================================
    // Tape navigation helpers
    // ==================================================================

    private static int navigateChain(JqDocument doc, int startIdx,
                                     byte[][] fieldSteps, int[] indexSteps) {
        int cur = startIdx;
        for (int s = 0; s < fieldSteps.length; s++) {
            cur = deref(doc.tape, cur);
            byte[] field = fieldSteps[s];
            if (field != null) {
                cur = findField(doc, cur, field);
            } else {
                cur = findArrayElement(doc, cur, indexSteps[s]);
            }
            if (cur < 0) return cur;
        }
        return cur;
    }

    private static int findField(JqDocument doc, int objIdx, byte[] target) {
        final long[] tape = doc.tape;
        long header = tape[objIdx];
        int tag = (int) (header >>> 60);
        if (tag != TAG_OBJECT) {
            return tag == TAG_NULL ? NOT_FOUND : FALLBACK;
        }
        int endIdx = (int) (header & MASK_30);
        int i = objIdx + 1;
        while (i < endIdx) {
            long kw = tape[i];
            int kTag = (int) (kw >>> 60);
            if (kTag == TAG_SKIP) {
                i = (int) (kw & MASK_30);
                continue;
            }
            int match = matchKeyWord(doc.data, tape, i, target);
            if (match == 1) return skip(tape, i); // value index
            if (match < 0) return FALLBACK;       // escaped wire key -> fallback
            int valIdx = skip(tape, i);
            i = skip(tape, valIdx);
        }
        return NOT_FOUND;
    }

    /**
     * Probe the cached tape-offset delta first (O(1) hit on uniform flat
     * objects in strict unique-key documents), falling back to
     * {@link #findField} on miss.
     *
     * <p>Soundness invariant: {@code (endIdx - objIdx - 1) == (count << 1)}
     * proves every entry occupies exactly 2 slots (1 key + 1 scalar/empty
     * value, no non-empty nested containers, no {@code TAG_SKIP}, no
     * {@code TAG_LONG_RANGE}), so any odd delta {@code cachedDelta} is
     * guaranteed to address a top-level key slot; {@code doc.uniqueKeys}
     * ensures no earlier duplicate key can exist.</p>
     */
    private static int findFieldCached(JqDocument doc, int objIdx, byte[] target, int cachedDelta) {
        if (doc.uniqueKeys && cachedDelta > 0 && (cachedDelta & 1) == 1) {
            final long[] tape = doc.tape;
            long header = tape[objIdx];
            int count = (int) ((header >>> 30) & MASK_30);
            int endIdx = (int) (header & MASK_30);
            if ((endIdx - objIdx - 1) == (count << 1)) {
                int candKey = objIdx + cachedDelta;
                if (candKey < endIdx) {
                    long kw = tape[candKey];
                    if ((int) (kw >>> 60) == TAG_STRING_CLEAN) {
                        int len = (int) (kw & MASK_29);
                        if (len == target.length) {
                            int start = (int) ((kw >>> 29) & MASK_31);
                            if (Arrays.equals(doc.data, start, start + len, target, 0, len)) {
                                return candKey + 1;
                            }
                        }
                    }
                }
            }
        }
        return findField(doc, objIdx, target);
    }

    private static int findArrayElement(JqDocument doc, int arrIdx, int targetIndex) {
        final long[] tape = doc.tape;
        long header = tape[arrIdx];
        int tag = (int) (header >>> 60);
        if (tag != TAG_ARRAY) {
            return tag == TAG_NULL ? NOT_FOUND : FALLBACK;
        }
        int count = (int) ((header >>> 30) & MASK_30);
        if (targetIndex >= count) return NOT_FOUND;
        int i = arrIdx + 1;
        for (int idx = 0; idx < targetIndex; idx++) {
            i = skip(tape, i);
        }
        return i;
    }

    /**
     * Compare key at {@code keyIdx} against clean UTF-8 {@code target}:
     * returns {@code 1} on match, {@code 0} on non-match, or {@code -1} if
     * the wire key contains backslash escapes (decline to fallback).
     */
    private static int matchKeyWord(byte[] data, long[] tape, int keyIdx, byte[] target) {
        long kw = tape[keyIdx];
        int tag = (int) (kw >>> 60);
        int start, len;
        if (tag == TAG_STRING_CLEAN) {
            len = (int) (kw & MASK_29);
            if (len != target.length) return 0;
            start = (int) ((kw >>> 29) & MASK_31);
            return Arrays.equals(data, start, start + len, target, 0, len) ? 1 : 0;
        }
        if (tag == TAG_STRING_ESC || tag == TAG_STRING_ESC_CANON) return -1;
        if (tag == TAG_LONG_RANGE) {
            int sub = (int) ((kw >>> 30) & MASK_30);
            if (sub == TAG_STRING_ESC || sub == TAG_STRING_ESC_CANON) return -1;
            len = (int) (tape[keyIdx + 1] & MASK_32);
            if (len != target.length) return 0;
            start = (int) (tape[keyIdx + 1] >>> 32);
            return Arrays.equals(data, start, start + len, target, 0, len) ? 1 : 0;
        }
        return -1;
    }

    private static JqObject projectObjectAt(JqDocument doc, JqValues.JsonByteReader reader,
                                            int idx, String[] outKeys, byte[][] srcFields) {
        final long[] tape = doc.tape;
        int resolved = deref(tape, idx);
        long header = tape[resolved];
        int tag = (int) (header >>> 60);
        if (tag == TAG_NULL) return allNullObject(outKeys);
        if (tag != TAG_OBJECT) return null;

        int n = outKeys.length;
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return allNullObject(outKeys);

        JqValue[] values = new JqValue[n];
        int remaining = n;
        int endIdx = (int) (header & MASK_30);
        int i = resolved + 1;
        while (i < endIdx) {
            long kw = tape[i];
            if ((int) (kw >>> 60) == TAG_SKIP) {
                i = (int) (kw & MASK_30);
                continue;
            }
            int kTag = effectiveTag(tape, i);
            if (kTag == TAG_STRING_ESC || kTag == TAG_STRING_ESC_CANON) return null; // escaped wire key -> fallback
            int kStart = rangeStart(tape, i);
            int kLen = rangeLen(tape, i);
            int valIdx = skip(tape, i);

            int matchedSlot = -1;
            for (int j = 0; j < n; j++) {
                if (values[j] != null) continue;
                byte[] expected = srcFields[j];
                if (expected.length == kLen
                        && Arrays.equals(doc.data, kStart, kStart + kLen, expected, 0, kLen)) {
                    matchedSlot = j;
                    break;
                }
            }
            if (matchedSlot >= 0) {
                JqValue parsed = doc.materialize(reader, valIdx);
                values[matchedSlot] = parsed;
                remaining--;
                byte[] matchedKey = srcFields[matchedSlot];
                for (int j = matchedSlot + 1; j < n; j++) {
                    if (values[j] == null && srcFields[j].length == kLen
                            && Arrays.equals(matchedKey, srcFields[j])) {
                        values[j] = parsed;
                        remaining--;
                    }
                }
                if (remaining == 0) {
                    return JqObject.ofArrays(outKeys, values, n);
                }
            }
            i = skip(tape, valIdx);
        }
        for (int j = 0; j < n; j++) {
            if (values[j] == null) values[j] = JqNull.NULL;
        }
        return JqObject.ofArrays(outKeys, values, n);
    }

    private static JqObject allNullObject(String[] outKeys) {
        JqValue[] nulls = new JqValue[outKeys.length];
        Arrays.fill(nulls, JqNull.NULL);
        return JqObject.ofArrays(outKeys, nulls, outKeys.length);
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
}
