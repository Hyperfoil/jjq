package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Build-time generated direct reader from JSON bytes to a Java type,
 * bypassing the {@code JqValue} tree (issue #170).
 *
 * <p>Implementations are emitted per eligible type by the Quarkus
 * augmentation step (and, in the future, the annotation processor) from
 * one {@link BindingSchema}: they drive a
 * {@link JqValues.JqCursor strict cursor} over the input, decode canonical
 * wire values into typed locals, and invoke the target constructor
 * directly. Anything outside the canonical fast path — unknown or escaped
 * field names, nested values, accepted coercions, duplicates, malformed
 * separators — throws {@link DirectReadFallbackException}, and the caller
 * re-runs the existing strict parse-plus-map path over the complete
 * original input. Fallback therefore reproduces today's exact behavior;
 * only a fully validated document constructs a value.</p>
 *
 * <p>Instances are stateless and thread-safe: all mutable cursor state,
 * locals and duplicate tracking live in {@link #read} locals, so one
 * reader is shared across endpoints and requests.</p>
 *
 * @param <T> the bound type
 */
public interface DirectReader<T> {

    /**
     * The bound type.
     *
     * @return the target class
     */
    Class<T> type();

    /**
     * Read one JSON document straight into the target type.
     *
     * @param json   the request bytes (buffered by the caller; not retained)
     * @param mapper the application mapper (for future nested delegation;
     *               the MVP flat backend does not consult it)
     * @return the constructed value (never a fallback signal)
     * @throws DirectReadFallbackException to run the existing path instead;
     *         user constructors, creators, converters and setters never run
     *         before this is thrown or a value is returned
     * @throws IllegalArgumentException on malformed input that the
     *         cursor detects itself, identical to the existing path
     */
    T read(byte[] json, JqMapper mapper);

    /**
     * Slice variant of {@link #read(byte[], JqMapper)} (issue #270): decode
     * the document in {@code json[offset, offset + length)}.
     *
     * <p>Generated readers override this with the same framing as
     * {@code read} — {@code strictCursor(json, offset, length)} plus
     * {@code beginDocument} and the end-of-input check <b>before</b> any
     * required-field check or user constructor invocation, preserving the
     * syntax-before-binding contract — decoding the slice in place with
     * zero copy (borrowed buffers are safe: every value is materialized).
     * The default implementation delegates to {@code read} over an owned
     * copy of the slice, so custom readers bind identically.</p>
     *
     * @param json   the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @param mapper the application mapper
     * @return the constructed value (never a fallback signal)
     * @throws DirectReadFallbackException to run the existing path instead
     */
    default T read(byte[] json, int offset, int length, JqMapper mapper) {
        if (offset == 0 && length == json.length) {
            return read(json, mapper);
        }
        return read(java.util.Arrays.copyOfRange(json, offset, offset + length), mapper);
    }

    /**
     * Decode one object at the cursor's current position: the same field
     * loop, required checks and construction as {@link #read}, minus the
     * document framing. Generated list readers drive this per array
     * element; the cursor must sit on the element's opening brace.
     *
     * <p>The default implementation is unsupported: only generated
     * readers (which share their decode with a generated list reader)
     * override it. Not intended for direct use by application code.</p>
     *
     * @param cursor the cursor positioned at the element's opening brace
     * @param mapper the application mapper (reserved, as in {@link #read})
     * @return the constructed element
     * @throws DirectReadFallbackException when this element falls outside
     *         the canonical fast path
     * @throws io.hyperfoil.tools.jjq.mapper.JqMapperException on required-field
     *         failures (callers consulting a list convert any element
     *         failure into a whole-list fallback so the tree path reports
     *         indexed errors)
     */
    default Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper) {
        throw new UnsupportedOperationException(
                "This reader does not support element decoding: " + getClass().getName());
    }

    /**
     * Wrap a user constructor failure in {@link JqMapperException} without
     * falling back to retry the constructor (issue #260).
     *
     * @param type  the target class being constructed
     * @param cause the exception thrown by the constructor
     * @return a {@link JqMapperException} wrapping {@code cause}
     */
    static JqMapperException constructFailed(Class<?> type, Throwable cause) {
        return new JqMapperException("Failed to construct " + type.getName(), cause, true);
    }

    /**
     * Wrap a user setter failure in {@link JqMapperException} without
     * falling back to retry construction (issue #260).
     *
     * @param fieldName the Java field name being written
     * @param type      the target class being populated
     * @param cause     the exception thrown by the setter
     * @return a {@link JqMapperException} wrapping {@code cause}
     */
    static JqMapperException writeFailed(String fieldName, Class<?> type, Throwable cause) {
        return new JqMapperException("Failed to write field '" + fieldName + "' on " + type.getName(), cause, true);
    }

    /**
     * Wrap a user creator invocation failure in {@link JqMapperException}
     * marked as a user invocation failure so callers never retry it.
     */
    static JqMapperException creatorFailed(String label, Class<?> type, Throwable cause) {
        return new JqMapperException("Failed to invoke " + label + " for " + type.getName(), cause, true);
    }

    /**
     * Wrap a pre-{@code endInput()} nested user invocation failure so the
     * top-level caller validates document syntax first and then rethrows
     * {@code e} without retrying any constructor (issues #260, #262).
     *
     * @param e the {@link JqMapperException} thrown while decoding a nested field
     * @return a {@link DirectReadFallbackException} carrying {@code e} when
     *         it originated from user constructor/setter code, or {@link DirectReadFallbackException#INSTANCE}
     */
    static DirectReadFallbackException userFailure(JqMapperException e) {
        if (e != null && e.isUserInvocationFailure()) {
            return DirectReadFallbackException.partial(null, e);
        }
        return DirectReadFallbackException.INSTANCE;
    }

    /**
     * Bridge for generated readers: decode one element or nested object,
     * converting non-user failures (fallback signal, required-field error,
     * cursor mismatch) into {@link DirectReadFallbackException#INSTANCE} while
     * propagating user constructor/setter failures without retry (issues #260, #262).
     *
     * @param reader the element reader (generated, with {@link #readAt})
     * @param cursor the cursor positioned at the element's opening brace
     * @param mapper the application mapper
     * @param <E>    the element type
     * @return the constructed element
     * @throws DirectReadFallbackException when the caller must fall back
     */
    static <E> E readElementAt(DirectReader<?> reader,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper) {
        try {
            @SuppressWarnings("unchecked")
            E element = (E) reader.readAt(cursor, mapper);
            return element;
        } catch (JqMapperException e) {
            if (e.isUserInvocationFailure()) throw e;
            throw DirectReadFallbackException.INSTANCE;
        } catch (RuntimeException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    /**
     * Decode a nested mapped field via {@code reader.readAt}, prepending
     * {@code fieldName} if a user constructor/setter fails (issue #262).
     */
    static <E> E readElementAt(DirectReader<?> reader,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName) {
        try {
            @SuppressWarnings("unchecked")
            E element = (E) reader.readAt(cursor, mapper);
            return element;
        } catch (JqMapperException e) {
            if (e.isUserInvocationFailure()) throw e.prependPath(fieldName);
            throw DirectReadFallbackException.INSTANCE;
        } catch (RuntimeException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    /**
     * Decode a nested collection/array element via {@code reader.readAt},
     * prepending {@code index} and {@code fieldName} if a user constructor/setter fails (issue #262).
     */
    static <E> E readElementAt(DirectReader<?> reader,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName, int index) {
        try {
            @SuppressWarnings("unchecked")
            E element = (E) reader.readAt(cursor, mapper);
            return element;
        } catch (JqMapperException e) {
            if (e.isUserInvocationFailure()) throw e.prependPath(index).prependPath(fieldName);
            throw DirectReadFallbackException.INSTANCE;
        } catch (RuntimeException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    /**
     * Decode a nested map value via {@code reader.readAt}, prepending
     * {@code mapKey} and {@code fieldName} if a user constructor/setter fails (issue #262).
     */
    static <E> E readElementAt(DirectReader<?> reader,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName, String mapKey) {
        try {
            @SuppressWarnings("unchecked")
            E element = (E) reader.readAt(cursor, mapper);
            return element;
        } catch (JqMapperException e) {
            if (e.isUserInvocationFailure()) throw e.prependPath(mapKey).prependPath(fieldName);
            throw DirectReadFallbackException.INSTANCE;
        } catch (RuntimeException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    /**
     * Decode a nested mapped object at the cursor's current position using
     * the mapper's resolved {@link DirectReader} for {@code type}, or fall
     * back cleanly if none is available or the element fails canonical checks.
     */
    static <E> E readNested(Class<E> type,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper) {
        if (mapper == null) throw DirectReadFallbackException.INSTANCE;
        DirectReader<E> nested = mapper.resolveDirectReader(type);
        if (nested == null) throw DirectReadFallbackException.INSTANCE;
        return readElementAt(nested, cursor, mapper);
    }

    /**
     * Decode a nested mapped field via {@link #readElementAt(DirectReader, JqValues.JqCursor, JqMapper, String)}.
     */
    static <E> E readNested(Class<E> type,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName) {
        if (mapper == null) throw DirectReadFallbackException.INSTANCE;
        DirectReader<E> nested = mapper.resolveDirectReader(type);
        if (nested == null) throw DirectReadFallbackException.INSTANCE;
        return readElementAt(nested, cursor, mapper, fieldName);
    }

    /**
     * Decode a nested collection/array element via {@link #readElementAt(DirectReader, JqValues.JqCursor, JqMapper, String, int)}.
     */
    static <E> E readNested(Class<E> type,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName, int index) {
        if (mapper == null) throw DirectReadFallbackException.INSTANCE;
        DirectReader<E> nested = mapper.resolveDirectReader(type);
        if (nested == null) throw DirectReadFallbackException.INSTANCE;
        return readElementAt(nested, cursor, mapper, fieldName, index);
    }

    /**
     * Decode a nested map value via {@link #readElementAt(DirectReader, JqValues.JqCursor, JqMapper, String, String)}.
     */
    static <E> E readNested(Class<E> type,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper,
            String fieldName, String mapKey) {
        if (mapper == null) throw DirectReadFallbackException.INSTANCE;
        DirectReader<E> nested = mapper.resolveDirectReader(type);
        if (nested == null) throw DirectReadFallbackException.INSTANCE;
        return readElementAt(nested, cursor, mapper, fieldName, mapKey);
    }

    /**
     * Decode a top-level JSON array directly into a {@link java.util.List}
     * using {@code elemReader.readAt} per element, bypassing {@code JqValue}
     * tree allocation.
     */
    static <E> java.util.List<E> readList(byte[] json, DirectReader<E> elemReader, JqMapper mapper) {
        return readList(json, 0, json.length, elemReader, mapper);
    }

    /**
     * Slice variant of {@link #readList(byte[], DirectReader, JqMapper)}
     * (issue #270): decodes the document in {@code json[offset, offset +
     * length)} without copying the slice. The element reader materializes
     * every value, so the input array is never retained; callers whose
     * buffer is borrowed (e.g. a heap-backed Netty {@code ByteBuf}) stay
     * zero-copy through the direct path.
     */
    static <E> java.util.List<E> readList(byte[] json, int offset, int length,
            DirectReader<E> elemReader, JqMapper mapper) {
        var cursor = JqValues.strictCursor(json, offset, length);
        if (!cursor.beginDocument()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        var list = new java.util.ArrayList<E>();
        while (cursor.nextElement()) {
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.partial(list);
                list.add(null);
            } else {
                try {
                    @SuppressWarnings("unchecked")
                    E element = (E) elemReader.readAt(cursor, mapper);
                    list.add(element);
                } catch (DirectReadFallbackException e) {
                    if (e.partialElementFailure() != null) {
                        throw DirectReadFallbackException.partial(list, e.partialElementFailure());
                    }
                    throw DirectReadFallbackException.partial(list);
                } catch (JqMapperException e) {
                    if (e.isUserInvocationFailure()) {
                        throw DirectReadFallbackException.partial(list, e);
                    }
                    throw DirectReadFallbackException.partial(list);
                } catch (RuntimeException e) {
                    throw DirectReadFallbackException.partial(list);
                }
            }
        }
        if (!cursor.endInput()) throw DirectReadFallbackException.partial(list);
        return list;
    }

    /**
     * Decode a top-level JSON array directly into a typed {@code E[]} array
     * using {@code elemReader.readAt} per element, bypassing {@code JqValue}
     * tree allocation.
     */
    @SuppressWarnings("unchecked")
    static <E> E[] readArray(byte[] json, Class<E> componentType,
            DirectReader<E> elemReader, JqMapper mapper) {
        java.util.List<E> list = readList(json, elemReader, mapper);
        E[] arr = (E[]) java.lang.reflect.Array.newInstance(componentType, list.size());
        return list.toArray(arr);
    }

    /**
     * Slice variant of {@link #readArray(byte[], Class, DirectReader, JqMapper)}
     * (issue #270): decodes the document in {@code json[offset, offset +
     * length)} without copying the slice (see
     * {@link #readList(byte[], int, int, DirectReader, JqMapper)}).
     */
    @SuppressWarnings("unchecked")
    static <E> E[] readArray(byte[] json, int offset, int length, Class<E> componentType,
            DirectReader<E> elemReader, JqMapper mapper) {
        java.util.List<E> list = readList(json, offset, length, elemReader, mapper);
        E[] arr = (E[]) java.lang.reflect.Array.newInstance(componentType, list.size());
        return list.toArray(arr);
    }

    /**
     * Slice variant of {@link #readArray(byte[], Object[], DirectReader, JqMapper)}
     * over a zero-length template (issue #270).
     */
    static <E> E[] readArray(byte[] json, int offset, int length, E[] template,
            DirectReader<E> elemReader, JqMapper mapper) {
        return readList(json, offset, length, elemReader, mapper).toArray(template);
    }

    /**
     * Decode a top-level JSON array directly into a typed {@code E[]} array
     * using a pre-allocated zero-length {@code template} array (preserving
     * partial-prefix fallback semantics via {@link #readList}).
     */
    static <E> E[] readArray(byte[] json, E[] template,
            DirectReader<E> elemReader, JqMapper mapper) {
        return readList(json, elemReader, mapper).toArray(template);
    }

    /**
     * Wrap an element {@link DirectReader} as a top-level {@code List<E>}
     * direct reader backed by {@link #readList} — lets build-time wiring
     * reuse a compile-time element reader without emitting an extra
     * {@code _ListDirectReader} class.
     */
    static <E> DirectReader<java.util.List<E>> listOf(DirectReader<E> elementReader) {
        java.util.Objects.requireNonNull(elementReader, "elementReader");
        return new DirectReader<>() {
            @SuppressWarnings("unchecked")
            @Override
            public Class<java.util.List<E>> type() {
                return (Class<java.util.List<E>>) (Class<?>) java.util.List.class;
            }

            @Override
            public java.util.List<E> read(byte[] json, JqMapper mapper) {
                return readList(json, elementReader, mapper);
            }

            @Override
            public java.util.List<E> read(byte[] json, int offset, int length, JqMapper mapper) {
                return readList(json, offset, length, elementReader, mapper);
            }
        };
    }

    /**
     * Wrap an element {@link DirectReader} as a top-level {@code E[]} array
     * direct reader backed by {@link #readList} with a cached zero-length
     * array template — lets build-time wiring reuse a compile-time element
     * reader without emitting an extra {@code _ArrayDirectReader} class.
     */
    @SuppressWarnings("unchecked")
    static <E> DirectReader<E[]> arrayOf(Class<E> componentType, DirectReader<E> elementReader) {
        java.util.Objects.requireNonNull(componentType, "componentType");
        java.util.Objects.requireNonNull(elementReader, "elementReader");
        E[] empty = (E[]) java.lang.reflect.Array.newInstance(componentType, 0);
        Class<E[]> arrayClass = (Class<E[]>) empty.getClass();
        return new DirectReader<>() {
            @Override
            public Class<E[]> type() {
                return arrayClass;
            }

            @Override
            public E[] read(byte[] json, JqMapper mapper) {
                return readList(json, elementReader, mapper).toArray(empty);
            }

            @Override
            public E[] read(byte[] json, int offset, int length, JqMapper mapper) {
                return readList(json, offset, length, elementReader, mapper).toArray(empty);
            }
        };
    }

    // ------------------------------------------------------------------
    // Shared value-scalar and primitive-array cursor readers (#227).
    // Each scalar reader takes the peeked ValueKind so callers pass their
    // already-computed classification instead of re-peeking (issue #276).
    // ------------------------------------------------------------------

    static short readShort(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.NUMBER || !cursor.readInt()) {
            throw DirectReadFallbackException.INSTANCE;
        }
        int v = cursor.intValue();
        if ((short) v != v) throw DirectReadFallbackException.INSTANCE;
        return (short) v;
    }

    static byte readByte(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.NUMBER || !cursor.readInt()) {
            throw DirectReadFallbackException.INSTANCE;
        }
        int v = cursor.intValue();
        if ((byte) v != v) throw DirectReadFallbackException.INSTANCE;
        return (byte) v;
    }

    static char readChar(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.STRING) {
            throw DirectReadFallbackException.INSTANCE;
        }
        String s = cursor.readString();
        if (s == null) throw DirectReadFallbackException.INSTANCE;
        if (s.length() == 1) return s.charAt(0);
        if (s.isEmpty()) return '\0';
        throw DirectReadFallbackException.INSTANCE;
    }

    static java.math.BigDecimal readBigDecimal(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.NUMBER) {
            throw DirectReadFallbackException.INSTANCE;
        }
        java.math.BigDecimal v = cursor.readBigDecimal();
        if (v == null) throw DirectReadFallbackException.INSTANCE;
        return v;
    }

    static java.math.BigInteger readBigInteger(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.NUMBER || !cursor.readLong()) {
            throw DirectReadFallbackException.INSTANCE;
        }
        return java.math.BigInteger.valueOf(cursor.longValue());
    }

    static java.util.UUID readUuid(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.STRING) {
            throw DirectReadFallbackException.INSTANCE;
        }
        String s = cursor.readString();
        if (s == null) throw DirectReadFallbackException.INSTANCE;
        try {
            return java.util.UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    static java.time.Instant readInstant(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk == JqValues.JqCursor.ValueKind.STRING) {
            String s = cursor.readString();
            if (s == null) throw DirectReadFallbackException.INSTANCE;
            java.time.Instant fast = parseIsoInstantFast(s);
            if (fast != null) return fast;
            try {
                return java.time.Instant.parse(s.trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw DirectReadFallbackException.INSTANCE;
            }
        }
        if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readLong()) {
            return java.time.Instant.ofEpochSecond(cursor.longValue());
        }
        throw DirectReadFallbackException.INSTANCE;
    }

    static java.time.LocalDate readLocalDate(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.STRING) {
            throw DirectReadFallbackException.INSTANCE;
        }
        String s = cursor.readString();
        if (s == null) throw DirectReadFallbackException.INSTANCE;
        java.time.LocalDate fast = parseIsoLocalDateFast(s);
        if (fast != null) return fast;
        try {
            return java.time.LocalDate.parse(s.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    static java.time.LocalTime readLocalTime(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.STRING) {
            throw DirectReadFallbackException.INSTANCE;
        }
        String s = cursor.readString();
        if (s == null) throw DirectReadFallbackException.INSTANCE;
        java.time.LocalTime fast = parseIsoLocalTimeFast(s);
        if (fast != null) return fast;
        try {
            return java.time.LocalTime.parse(s.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    static java.time.LocalDateTime readLocalDateTime(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk != JqValues.JqCursor.ValueKind.STRING) {
            throw DirectReadFallbackException.INSTANCE;
        }
        String s = cursor.readString();
        if (s == null) throw DirectReadFallbackException.INSTANCE;
        java.time.LocalDateTime fast = parseIsoLocalDateTimeFast(s);
        if (fast != null) return fast;
        try {
            return java.time.LocalDateTime.parse(s.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw DirectReadFallbackException.INSTANCE;
        }
    }

    private static int parse2Digits(String s, int off) {
        int d0 = s.charAt(off) - '0';
        int d1 = s.charAt(off + 1) - '0';
        if ((d0 | d1) < 0 || d0 > 9 || d1 > 9) return -1;
        return d0 * 10 + d1;
    }

    private static int parse4Digits(String s, int off) {
        int hi = parse2Digits(s, off);
        int lo = parse2Digits(s, off + 2);
        return (hi | lo) < 0 ? -1 : hi * 100 + lo;
    }

    private static int parseNanos(String s, int start, int end) {
        int len = end - start;
        if (len < 1 || len > 9) return -1;
        int val = 0;
        for (int i = start; i < end; i++) {
            int d = s.charAt(i) - '0';
            if (d < 0 || d > 9) return -1;
            val = val * 10 + d;
        }
        for (int i = len; i < 9; i++) {
            val *= 10;
        }
        return val;
    }

    private static java.time.LocalDate parseIsoLocalDateFast(String s) {
        if (s.length() != 10 || s.charAt(4) != '-' || s.charAt(7) != '-') return null;
        int y = parse4Digits(s, 0);
        int m = parse2Digits(s, 5);
        int d = parse2Digits(s, 8);
        if ((y | m | d) < 0 || m < 1 || m > 12 || d < 1 || d > 31) return null;
        try {
            return java.time.LocalDate.of(y, m, d);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    private static java.time.LocalTime parseIsoLocalTimeFast(String s) {
        int len = s.length();
        if (len < 8 || len > 18 || s.charAt(2) != ':' || s.charAt(5) != ':') return null;
        int h = parse2Digits(s, 0);
        int mi = parse2Digits(s, 3);
        int sec = parse2Digits(s, 6);
        if ((h | mi | sec) < 0 || h > 23 || mi > 59 || sec > 59) return null;
        int nanos = 0;
        if (len > 8) {
            if (s.charAt(8) != '.') return null;
            nanos = parseNanos(s, 9, len);
            if (nanos < 0) return null;
        }
        return java.time.LocalTime.of(h, mi, sec, nanos);
    }

    private static java.time.LocalDateTime parseIsoLocalDateTimeFast(String s) {
        int len = s.length();
        if (len < 19 || len > 29 || s.charAt(4) != '-' || s.charAt(7) != '-'
                || s.charAt(10) != 'T' || s.charAt(13) != ':' || s.charAt(16) != ':') {
            return null;
        }
        int y = parse4Digits(s, 0);
        int m = parse2Digits(s, 5);
        int d = parse2Digits(s, 8);
        int h = parse2Digits(s, 11);
        int mi = parse2Digits(s, 14);
        int sec = parse2Digits(s, 17);
        if ((y | m | d | h | mi | sec) < 0
                || m < 1 || m > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || sec > 59) {
            return null;
        }
        int nanos = 0;
        if (len > 19) {
            if (s.charAt(19) != '.') return null;
            nanos = parseNanos(s, 20, len);
            if (nanos < 0) return null;
        }
        try {
            return java.time.LocalDateTime.of(y, m, d, h, mi, sec, nanos);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    private static java.time.Instant parseIsoInstantFast(String s) {
        int len = s.length();
        if (len < 20 || len > 30 || s.charAt(len - 1) != 'Z'
                || s.charAt(4) != '-' || s.charAt(7) != '-' || s.charAt(10) != 'T'
                || s.charAt(13) != ':' || s.charAt(16) != ':') {
            return null;
        }
        int y = parse4Digits(s, 0);
        int m = parse2Digits(s, 5);
        int d = parse2Digits(s, 8);
        int h = parse2Digits(s, 11);
        int mi = parse2Digits(s, 14);
        int sec = parse2Digits(s, 17);
        if ((y | m | d | h | mi | sec) < 0
                || m < 1 || m > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || sec > 59) {
            return null;
        }
        int nanos = 0;
        if (len > 20) {
            if (s.charAt(19) != '.') return null;
            nanos = parseNanos(s, 20, len - 1);
            if (nanos < 0) return null;
        }
        try {
            long epochDay = java.time.LocalDate.of(y, m, d).toEpochDay();
            return java.time.Instant.ofEpochSecond(epochDay * 86_400L + h * 3_600L + mi * 60L + sec, nanos);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    static java.time.OffsetDateTime readOffsetDateTime(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk == JqValues.JqCursor.ValueKind.STRING) {
            String s = cursor.readString();
            if (s == null) throw DirectReadFallbackException.INSTANCE;
            try {
                return java.time.OffsetDateTime.parse(s.trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw DirectReadFallbackException.INSTANCE;
            }
        }
        if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readLong()) {
            return java.time.Instant.ofEpochSecond(cursor.longValue()).atOffset(java.time.ZoneOffset.UTC);
        }
        throw DirectReadFallbackException.INSTANCE;
    }

    static java.time.ZonedDateTime readZonedDateTime(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk == JqValues.JqCursor.ValueKind.STRING) {
            String s = cursor.readString();
            if (s == null) throw DirectReadFallbackException.INSTANCE;
            try {
                return java.time.ZonedDateTime.parse(s.trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw DirectReadFallbackException.INSTANCE;
            }
        }
        if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readLong()) {
            return java.time.Instant.ofEpochSecond(cursor.longValue()).atZone(java.time.ZoneOffset.UTC);
        }
        throw DirectReadFallbackException.INSTANCE;
    }

    static java.time.Duration readDuration(JqValues.JqCursor cursor, JqValues.JqCursor.ValueKind pk) {
        if (pk == JqValues.JqCursor.ValueKind.STRING) {
            String s = cursor.readString();
            if (s == null) throw DirectReadFallbackException.INSTANCE;
            try {
                return java.time.Duration.parse(s.trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw DirectReadFallbackException.INSTANCE;
            }
        }
        if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readLong()) {
            return java.time.Duration.ofSeconds(cursor.longValue());
        }
        throw DirectReadFallbackException.INSTANCE;
    }

    static int[] readIntArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new int[0];
        int[] buf = new int[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = 0;
            } else if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readInt()) {
                buf[size++] = cursor.intValue();
            } else {
                throw DirectReadFallbackException.INSTANCE;
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static long[] readLongArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new long[0];
        long[] buf = new long[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = 0L;
            } else if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readLong()) {
                buf[size++] = cursor.longValue();
            } else {
                throw DirectReadFallbackException.INSTANCE;
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static double[] readDoubleArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new double[0];
        double[] buf = new double[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = 0.0d;
            } else if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readDouble()) {
                buf[size++] = cursor.doubleValue();
            } else {
                throw DirectReadFallbackException.INSTANCE;
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static float[] readFloatArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new float[0];
        float[] buf = new float[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = 0.0f;
            } else if (pk == JqValues.JqCursor.ValueKind.NUMBER && cursor.readDouble()) {
                buf[size++] = cursor.floatValue();
            } else {
                throw DirectReadFallbackException.INSTANCE;
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static boolean[] readBooleanArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new boolean[0];
        boolean[] buf = new boolean[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = false;
            } else if ((pk == JqValues.JqCursor.ValueKind.TRUE || pk == JqValues.JqCursor.ValueKind.FALSE)
                    && cursor.readBoolean()) {
                buf[size++] = cursor.booleanValue();
            } else {
                throw DirectReadFallbackException.INSTANCE;
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static short[] readShortArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new short[0];
        short[] buf = new short[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = (short) 0;
            } else {
                buf[size++] = readShort(cursor, pk);
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static byte[] readByteArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new byte[0];
        byte[] buf = new byte[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = (byte) 0;
            } else {
                buf[size++] = readByte(cursor, pk);
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }

    static char[] readCharArray(JqValues.JqCursor cursor) {
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.nextElement()) return new char[0];
        char[] buf = new char[8];
        int size = 0;
        do {
            if (size == buf.length) buf = java.util.Arrays.copyOf(buf, size << 1);
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                buf[size++] = '\0';
            } else {
                buf[size++] = readChar(cursor, pk);
            }
        } while (cursor.nextElement());
        return size == buf.length ? buf : java.util.Arrays.copyOf(buf, size);
    }
}
