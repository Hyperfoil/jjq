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
     * Bridge for generated list readers: decode one element, converting
     * any element failure (fallback signal, required-field error,
     * constructor failure) into a whole-list
     * {@link DirectReadFallbackException} — the tree path then reports
     * indexed binding errors and keeps syntax-before-binding precedence.
     *
     * @param reader the element reader (generated, with {@link #readAt})
     * @param cursor the cursor positioned at the element's opening brace
     * @param mapper the application mapper
     * @param <E>    the element type
     * @return the constructed element
     * @throws DirectReadFallbackException when the list must fall back
     */
    static <E> E readElementAt(DirectReader<?> reader,
            io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper) {
        try {
            @SuppressWarnings("unchecked")
            E element = (E) reader.readAt(cursor, mapper);
            return element;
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
     * Decode a top-level JSON array directly into a {@link java.util.List}
     * using {@code elemReader.readAt} per element, bypassing {@code JqValue}
     * tree allocation.
     */
    static <E> java.util.List<E> readList(byte[] json, DirectReader<E> elemReader, JqMapper mapper) {
        var cursor = JqValues.strictCursor(json);
        if (!cursor.beginDocument()) throw DirectReadFallbackException.INSTANCE;
        if (!cursor.beginArray()) throw DirectReadFallbackException.INSTANCE;
        var list = new java.util.ArrayList<E>();
        while (cursor.nextElement()) {
            var pk = cursor.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) throw DirectReadFallbackException.INSTANCE;
                list.add(null);
            } else {
                list.add(readElementAt(elemReader, cursor, mapper));
            }
        }
        if (!cursor.endInput()) throw DirectReadFallbackException.INSTANCE;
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
        };
    }
}
