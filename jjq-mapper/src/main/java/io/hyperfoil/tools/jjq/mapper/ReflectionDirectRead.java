package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Direct reflection deserialization plan for one {@link ClassMapping}
 * (issue #230): decodes canonical JSON into constructor arguments or setter
 * values through {@link JqValues.JqCursor} — the same cursor, key matching
 * and value readers the generated {@link DirectReader}s use — without
 * building the {@code JqValue} tree.
 *
 * <p>Mirrors {@code #228}'s eligibility-and-fallback contract: anything
 * outside the canonical happy path (unknown keys under
 * {@code FAIL_ON_UNKNOWN}, duplicates, escaped field names, coercible but
 * naked forms like strings-for-numbers, non-canonical numbers, malformed
 * separators, trailing content, conversion failures) throws
 * {@link DirectReadFallbackException}, and the caller re-runs the existing
 * tree path over the complete original input — reproducing today's exact
 * accepted values and error behavior. Only a fully validated document
 * constructs a value.</p>
 *
 * <p>Instances are immutable and thread-safe: all per-document state lives
 * in the cursor and decode locals.</p>
 */
final class ReflectionDirectRead {

    private static final DirectReadFallbackException FALLBACK = DirectReadFallbackException.INSTANCE;
    /** Key count above which matching uses the slot table (processor parity). */
    private static final int KEY_TABLE_ABOVE_KEYS = 10;
    /** seen-bitmap width: one long covers 62 slots + safety. */
    private static final int MAX_SLOTS = 62;
    /** Element-kind recursion guard (List<List<...>> depth; terminates raw self-references). */
    private static final int MAX_ELEMENT_DEPTH = 4;
    /**
     * Object-nesting guard for the recursive RECORD decode: beyond this the
     * plan falls back so the tree path enforces the exact maxDepth policy
     * (and the JVM stack never sees unbounded recursion on self-referential
     * types). Realistic DTO nesting stays far below it.
     */
    private static final int MAX_OBJECT_DEPTH = 64;

    /** Per-slot decode plan: one bound wire name and how to decode its value. */
    private static final class Slot {
        final FieldMapping field;        // writeValue target (POJO) and wire name
        final TypeConverter.Kind kind;   // pre-resolved decode strategy
        final Class<?> raw;              // declared type (component type for ARRAY)
        final Type genericType;          // declared generic type (element extraction)
        final Slot element;              // inner plan for OPTIONAL/LIST/SET/MAP/ARRAY
        final Object nullDefault;        // value for JSON null (and POJO-absent initialization)
        /**
         * Write index in the single value array: the constructor argument
         * position on the record path, the slot index itself on the POJO
         * path — one array serves both constructions without a remap loop.
         */
        final int targetIndex;

        Slot(FieldMapping field, TypeConverter.Kind kind, Class<?> raw, Type genericType,
             Slot element, Object nullDefault, int targetIndex) {
            this.field = field;
            this.kind = kind;
            this.raw = raw;
            this.genericType = genericType;
            this.element = element;
            this.nullDefault = nullDefault;
            this.targetIndex = targetIndex;
        }
    }

    private final Class<?> type;
    /** Type-level unknown-key opt-out (issue #285 review). */
    private final boolean skipUnknownForThisType;
    /** Invoke POJO setters in JSON document key order (JSON-B parity). */
    private final boolean bindDocumentOrder;
    private final Slot[] slots;
    private final byte[][] keys;
    private final int[] hashes;
    /** Slot probe table for wide readers; null unless keys exceed the threshold. */
    private final int[] tableSlots;
    /**
     * Required slots in the required set's declaration iteration order —
     * the tree's {@code checkRequired} reporting order. Null when no field
     * is required (the common case: the check no-ops without a loop).
     */
    private final int[] requiredSlots;
    /** Record spreader over Object[] (null for the POJO no-arg + setters path). */
    private final MethodHandle spreader;
    /** POJO no-arg constructor (null on the record path). */
    private final MethodHandle noArgConstructor;
    /** Non-null when {@code spreader} invokes a {@code @JqCreator}/{@code @JsonCreator}. */
    private final String creatorLabel;

    private ReflectionDirectRead(Class<?> type, Slot[] slots, byte[][] keys, int[] hashes,
                                 int[] tableSlots, int[] requiredSlots,
                                 MethodHandle spreader, MethodHandle noArgConstructor,
                                 boolean skipUnknownForThisType, boolean bindDocumentOrder,
                                 String creatorLabel) {
        this.skipUnknownForThisType = skipUnknownForThisType;
        this.bindDocumentOrder = bindDocumentOrder;
        this.type = type;
        this.slots = slots;
        this.keys = keys;
        this.hashes = hashes;
        this.tableSlots = tableSlots;
        this.requiredSlots = requiredSlots;
        this.spreader = spreader;
        this.noArgConstructor = noArgConstructor;
        this.creatorLabel = creatorLabel;
    }

    /**
     * Build the plan for a mapping's deserialization fields, or null when
     * any bound field needs machinery the cursor cannot express (callers
     * pre-gate builders, delegating creators, identity, any-setters and
     * polymorphic membership).
     *
     * @param type              the mapped type (error labels)
     * @param deser             the deserialization fields in binding order
     * @param pojo              true for the no-arg + setters construction path
     * @param spreader          the record/creator spreader (null on the POJO path)
     * @param noArg             the POJO no-arg constructor (null on the record path)
     * @param required          required wire names (absent keys fail binding)
     * @param skipUnknown       true when the type opts out of unknown-key failures
     * @param bindDocumentOrder true when POJO setters must run in JSON key order
     * @param creatorLabel      creator description, or null
     */
    static ReflectionDirectRead create(Class<?> type, FieldMapping[] deser, boolean pojo,
                                       MethodHandle spreader, MethodHandle noArg,
                                       Set<String> required, boolean skipUnknown,
                                       boolean bindDocumentOrder, String creatorLabel) {
        List<Slot> slotList = new ArrayList<>(deser.length);
        for (FieldMapping field : deser) {
            if (pojo) {
                // Skipped fields bind nothing in the tree path: their keys
                // behave as unknowns (skipped lenient, fallback strict).
                if (field.isIgnored() || field.skipDeserialize() || !field.hasSetter()) continue;
            } else {
                // Records feed every component to the constructor: skipped
                // or program-bound components cannot be served here.
                if (field.isIgnored() || field.skipDeserialize()) return null;
            }
            if (field.usesProgram() || field.aliases() != null
                    || field.hasCustomConverter() || field.hasFormatter()
                    || field.isGeneric()) {
                // Programs, aliases, converters, formatters, and
                // type-variable declarations (issue #283 review: a bounded
                // T erases to a concrete class that would silently drop the
                // parameterized argument) all stay on ClassMapping.
                return null;
            }
            int targetIndex = pojo ? slotList.size() : field.constructorIndex();
            Slot slot = buildSlot(field, field.type(), field.genericType(), 0, targetIndex);
            if (slot == null) return null;
            slotList.add(slot);
        }
        if (slotList.size() > MAX_SLOTS) return null;
        // Required wires in the tree's reporting order (declaration order);
        // every wire must land on a slot, else the plan would skip a check
        // the tree performs (e.g. required on an ignored field).
        int[] requiredSlots = null;
        if (!required.isEmpty()) {
            requiredSlots = new int[required.size()];
            int r = 0;
            for (String wire : required) {
                int slotIndex = -1;
                for (int i = 0; i < slotList.size(); i++) {
                    if (slotList.get(i).field.jsonName().equals(wire)) {
                        slotIndex = i;
                        break;
                    }
                }
                if (slotIndex < 0) return null;
                requiredSlots[r++] = slotIndex;
            }
        }
        int n = slotList.size();
        Slot[] slots = slotList.toArray(new Slot[0]);
        byte[][] keys = new byte[n][];
        int[] hashes = new int[n];
        for (int i = 0; i < n; i++) {
            byte[] encoded = JqValues.cleanUtf8Key(slots[i].field.jsonName());
            if (encoded == null) return null;
            keys[i] = encoded;
            hashes[i] = JqValues.hashFieldName(encoded, 0, encoded.length);
        }
        int[] tableSlots = n > KEY_TABLE_ABOVE_KEYS ? JqValues.buildKeySlots(keys, hashes) : null;
        return new ReflectionDirectRead(type, slots, keys, hashes, tableSlots, requiredSlots,
                spreader, noArg, skipUnknown, bindDocumentOrder, creatorLabel);
    }

    /**
     * Resolve one slot's decode plan. Returns null for kinds the cursor
     * cannot decode (JQ_VALUE, unknown types) or declared collection
     * shapes whose concrete binding the plan does not replicate.
     */
    private static Slot buildSlot(FieldMapping field, Class<?> raw, Type generic, int depth,
                                  int targetIndex) {
        if (depth > MAX_ELEMENT_DEPTH) return null;
        TypeConverter.Kind kind = TypeConverter.resolveKind(raw, generic);
        Slot element;
        switch (kind) {
            case STRING, INT, LONG, DOUBLE, FLOAT, BOOLEAN, SHORT, BYTE, CHAR,
                    BIG_DECIMAL, BIG_INTEGER, UUID, ENUM, URI, URL,
                    INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME, OFFSET_DATE_TIME,
                    ZONED_DATE_TIME, DURATION, PERIOD, YEAR, YEAR_MONTH, MONTH_DAY,
                    OFFSET_TIME, ZONE_ID, ZONE_OFFSET, BYTE_ARRAY, BYTE_BUFFER, RECORD -> element = null;
            case OPTIONAL -> {
                Type inner = typeArgument(generic, 0);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1, 0);
            }
            case LIST, SET -> {
                if (raw != List.class && raw != ArrayList.class && raw != java.util.Collection.class
                        && raw != Iterable.class
                        && (kind != TypeConverter.Kind.SET || (raw != Set.class
                        && raw != LinkedHashSet.class && raw != HashSet.class))) {
                    return null; // LinkedList/Queue/TreeSet/EnumSet/custom shapes keep the tree path
                }
                Type inner = typeArgument(generic, 0);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1, 0);
            }
            case MAP -> {
                if (raw != java.util.Map.class && raw != LinkedHashMap.class && raw != HashMap.class) {
                    return null; // sorted/custom map shapes keep the tree path
                }
                if (TypeConverter.rawClass(typeArgument(generic, 0)) != String.class) {
                    // Non-String keys keep the tree path (issue #284): keys
                    // convert per the declared key type there, exactly like
                    // the generated-reader gate (String keys only).
                    return null;
                }
                Type inner = typeArgument(generic, 1);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1, 0);
            }
            case ARRAY -> {
                Class<?> component = raw.getComponentType();
                element = buildSlot(null, component, component, depth + 1, 0);
            }
            default -> {
                return null; // JQ_VALUE, DEFAULT
            }
        }
        if (element == null && (kind == TypeConverter.Kind.OPTIONAL || kind == TypeConverter.Kind.LIST
                || kind == TypeConverter.Kind.SET || kind == TypeConverter.Kind.MAP
                || kind == TypeConverter.Kind.ARRAY)) {
            return null; // unsupported element plan disqualifies the field
        }
        Object nullDefault = kind == TypeConverter.Kind.OPTIONAL
                ? java.util.Optional.empty()
                : TypeConverter.defaultValue(raw);
        return new Slot(field, kind, raw, generic, element, nullDefault, targetIndex);
    }

    /** The i-th type argument of a parameterized type, {@code Object.class} when absent. */
    private static Type typeArgument(Type generic, int index) {
        if (generic instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length > index) return args[index];
        }
        return Object.class;
    }

    // ------------------------------------------------------------------
    // Decoding
    // ------------------------------------------------------------------

    /** Read one complete document (the {@code read(byte[], JqMapper)} entry). */
    Object read(byte[] json, JqMapper mapper) {
        return read(json, 0, json.length, mapper);
    }

    /** Slice variant of {@link #read(byte[], JqMapper)}. */
    Object read(byte[] json, int offset, int length, JqMapper mapper) {
        JqValues.JqCursor c = JqValues.strictCursor(json, offset, length);
        if (!c.beginDocument()) throw FALLBACK;
        return readObjectAt(c, mapper, true, 0);
    }

    /** Read a top-level JSON array of this mapped type directly into an {@link ArrayList}. */
    List<Object> readList(byte[] json, JqMapper mapper) {
        return readList(json, 0, json.length, mapper);
    }

    /** Slice variant of {@link #readList(byte[], JqMapper)}. */
    List<Object> readList(byte[] json, int offset, int length, JqMapper mapper) {
        JqValues.JqCursor c = JqValues.strictCursor(json, offset, length);
        if (!c.beginDocument()) throw FALLBACK;
        if (!c.beginArray()) throw FALLBACK;
        ArrayList<Object> list = new ArrayList<>();
        while (c.nextElement()) {
            JqValues.JqCursor.ValueKind pk = c.peekValue();
            if (pk == JqValues.JqCursor.ValueKind.NULL) {
                if (!c.readNull()) throw DirectReadFallbackException.partial(list);
                list.add(null);
            } else {
                try {
                    list.add(readObjectAt(c, mapper, false, 0));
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
        if (!c.endInput()) throw DirectReadFallbackException.partial(list);
        return list;
    }

    /** Read a top-level JSON array of this mapped type into a typed {@code E[]} array. */
    @SuppressWarnings("unchecked")
    <E> E[] readArray(byte[] json, int offset, int length, Class<E> componentType, JqMapper mapper) {
        List<Object> list = readList(json, offset, length, mapper);
        E[] arr = (E[]) java.lang.reflect.Array.newInstance(componentType, list.size());
        return list.toArray(arr);
    }

    /**
     * Decode one object at the cursor's current position: the field loop,
     * required checks and construction, minus the document framing
     * (nested values pass {@code checkEnd = false}).
     */
    Object readObjectAt(JqValues.JqCursor c, JqMapper mapper, boolean checkEnd, int depth) {
        if (depth > MAX_OBJECT_DEPTH) throw FALLBACK;
        if (!c.beginObject()) throw FALLBACK;
        Slot[] slots = this.slots;
        int n = slots.length;
        // One value array serves both constructions: targetIndex is the
        // constructor position (records) or the slot itself (POJOs).
        // Defaults must land at their target index, not the slot index —
        // @JqOrder reorders slots away from constructor positions, and a
        // slot-indexed fill would corrupt absent fields' defaults.
        Object[] args = new Object[n];
        for (int i = 0; i < n; i++) args[slots[i].targetIndex] = slots[i].nullDefault;
        long seen = 0L;
        boolean recordOrder = spreader == null && bindDocumentOrder;
        long docOrder = 0L;
        byte[] docOrderArr = recordOrder && n > 10 ? new byte[n] : null;
        int docCount = 0;
        while (c.nextField()) {
            int k = tableSlots != null
                    ? c.fieldIndexTable(keys, hashes, tableSlots)
                    : c.fieldIndexHashed(keys, hashes);
            if (k < 0) {
                if (k == JqValues.JqCursor.UNKNOWN_FIELD
                        && (!mapper.isFailOnUnknownProperties()
                            // Type-level opt-out (issue #285 review): Jackson
                            // @JsonIgnoreProperties(ignoreUnknown = true)
                            // skips unknowns in place here too, instead of
                            // falling back to the tree path on every document.
                            || skipUnknownForThisType)
                        && c.skipUnknownField()) {
                    continue;
                }
                throw FALLBACK;
            }
            long bit = 1L << k;
            if ((seen & bit) != 0L) throw FALLBACK; // duplicates: the tree applies its policy
            seen |= bit;
            if (recordOrder) {
                if (docOrderArr == null) {
                    docOrder |= ((long) k) << (docCount * 6);
                } else {
                    docOrderArr[docCount] = (byte) k;
                }
                docCount++;
            }
            if (!c.expectColon()) throw FALLBACK;
            try {
                args[slots[k].targetIndex] = decodeValue(c, slots[k], mapper, depth);
            } catch (JqMapperException e) {
                if (e.isUserInvocationFailure()) {
                    e.prependPath(slots[k].field.jsonName());
                    if (checkEnd) throw DirectReader.userFailure(e);
                    throw e;
                }
                throw FALLBACK;
            } catch (RuntimeException e) {
                // Conversion failures (bridge kinds) fall back so the tree
                // path reports them with its own ordering and paths.
                throw FALLBACK;
            }
        }
        if (checkEnd && !c.endInput()) throw FALLBACK;
        if (requiredSlots != null) {
            for (int slotIndex : requiredSlots) {
                if ((seen & (1L << slotIndex)) == 0L) {
                    String wire = slots[slotIndex].field.jsonName();
                    throw new JqMapperException("Missing required field \"" + wire + "\" for "
                            + type.getSimpleName()).prependPath(wire);
                }
            }
        }
        if (spreader != null) {
            try {
                return spreader.invoke(args);
            } catch (Error err) {
                throw err;
            } catch (JqMapperException e) {
                if (creatorLabel != null) throw e.markUserInvocationFailure();
                throw DirectReader.constructFailed(type, e);
            } catch (Throwable t) {
                if (creatorLabel != null) {
                    throw DirectReader.creatorFailed(creatorLabel, type, t);
                }
                throw DirectReader.constructFailed(type, t);
            }
        }
        Object instance;
        try {
            instance = noArgConstructor.invoke();
        } catch (Error err) {
            throw err;
        } catch (Throwable t) {
            throw DirectReader.constructFailed(type, t);
        }
        if (recordOrder) {
            if (docOrderArr == null) {
                for (int i = 0; i < docCount; i++) {
                    int idx = (int) ((docOrder >>> (i * 6)) & 0x3FL);
                    slots[idx].field.writeValue(instance, args[idx]);
                }
            } else {
                for (int i = 0; i < docCount; i++) {
                    int idx = docOrderArr[i] & 0xFF;
                    slots[idx].field.writeValue(instance, args[idx]);
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                if ((seen & (1L << i)) != 0L) {
                    slots[i].field.writeValue(instance, args[i]);
                }
            }
        }
        return instance;
    }

    /** Decode one value (object field, array element or map value) per the slot's plan. */
    private static Object decodeValue(JqValues.JqCursor c, Slot s, JqMapper mapper, int depth) {
        // Registry gate (issue #288 review): a mapper-registered converter
        // owns the target type's wire form on EVERY path. The plans below
        // decode built-in kinds inline (temporal, UUID, numbers, strings,
        // null) and would otherwise bypass the converter whenever the
        // input happens to match the built-in wire shape.
        if (mapper.hasRegisteredConverters() && mapper.registeredConverter(s.raw) != null) {
            throw FALLBACK;
        }
        JqValues.JqCursor.ValueKind pk = c.peekValue();
        if (pk == JqValues.JqCursor.ValueKind.NULL) {
            if (!c.readNull()) throw FALLBACK;
            return s.nullDefault;
        }
        switch (s.kind) {
            case STRING -> {
                if (pk != JqValues.JqCursor.ValueKind.STRING) throw FALLBACK;
                String v = c.readString();
                if (v == null) throw FALLBACK;
                return v;
            }
            case INT -> {
                if (pk != JqValues.JqCursor.ValueKind.NUMBER || !c.readInt()) throw FALLBACK;
                return c.intValue();
            }
            case LONG -> {
                if (pk != JqValues.JqCursor.ValueKind.NUMBER || !c.readLong()) throw FALLBACK;
                return c.longValue();
            }
            case DOUBLE -> {
                if (pk != JqValues.JqCursor.ValueKind.NUMBER || !c.readDouble()) throw FALLBACK;
                return c.doubleValue();
            }
            case FLOAT -> {
                if (pk != JqValues.JqCursor.ValueKind.NUMBER || !c.readDouble()) throw FALLBACK;
                return c.floatValue();
            }
            case SHORT -> {
                return DirectReader.readShort(c, pk);
            }
            case BYTE -> {
                return DirectReader.readByte(c, pk);
            }
            case CHAR -> {
                return DirectReader.readChar(c, pk);
            }
            case BOOLEAN -> {
                if ((pk != JqValues.JqCursor.ValueKind.TRUE && pk != JqValues.JqCursor.ValueKind.FALSE)
                        || !c.readBoolean()) throw FALLBACK;
                return c.booleanValue();
            }
            case BIG_DECIMAL -> {
                return DirectReader.readBigDecimal(c, pk);
            }
            case BIG_INTEGER -> {
                return DirectReader.readBigInteger(c, pk);
            }
            case UUID -> {
                return DirectReader.readUuid(c, pk);
            }
            case INSTANT -> {
                return DirectReader.readInstant(c, pk);
            }
            case LOCAL_DATE -> {
                return DirectReader.readLocalDate(c, pk);
            }
            case LOCAL_TIME -> {
                return DirectReader.readLocalTime(c, pk);
            }
            case LOCAL_DATE_TIME -> {
                return DirectReader.readLocalDateTime(c, pk);
            }
            case OFFSET_DATE_TIME -> {
                return DirectReader.readOffsetDateTime(c, pk);
            }
            case ZONED_DATE_TIME -> {
                return DirectReader.readZonedDateTime(c, pk);
            }
            case DURATION -> {
                return DirectReader.readDuration(c, pk);
            }
            case BYTE_ARRAY -> {
                return DirectReader.readByteArray(c, pk);
            }
            case BYTE_BUFFER -> {
                return DirectReader.readByteBuffer(c, pk);
            }
            case ENUM, URI, URL, PERIOD, YEAR, YEAR_MONTH, MONTH_DAY, OFFSET_TIME,
                    ZONE_ID, ZONE_OFFSET -> {
                // JqString bridge: the tree conversion runs unchanged, so
                // wire-named enums, leniency and string coercions stay exact.
                if (pk != JqValues.JqCursor.ValueKind.STRING) throw FALLBACK;
                String v = c.readString();
                if (v == null) throw FALLBACK;
                return TypeConverter.convert(JqString.of(v), s.kind, s.raw, s.genericType, mapper);
            }
            case OPTIONAL -> {
                return java.util.Optional.ofNullable(decodeValue(c, s.element, mapper, depth));
            }
            case RECORD -> {
                return readNested(s.raw, c, mapper, depth);
            }
            case LIST, SET -> {
                if (!c.beginArray()) throw FALLBACK;
                java.util.Collection<Object> coll = s.kind == TypeConverter.Kind.SET
                        ? (s.raw == HashSet.class ? new HashSet<>() : new LinkedHashSet<>())
                        : new ArrayList<>();
                int idx = 0;
                while (c.nextElement()) {
                    try {
                        coll.add(decodeValue(c, s.element, mapper, depth));
                    } catch (JqMapperException e) {
                        if (e.isUserInvocationFailure()) throw e.prependPath(idx);
                        throw FALLBACK;
                    }
                    idx++;
                }
                return coll;
            }
            case ARRAY -> {
                // Primitive components take the zero-boxing generated readers
                // (#227); object components decode then reflectively fill.
                Class<?> component = s.raw.getComponentType();
                if (component == int.class) return DirectReader.readIntArray(c);
                if (component == long.class) return DirectReader.readLongArray(c);
                if (component == double.class) return DirectReader.readDoubleArray(c);
                if (component == float.class) return DirectReader.readFloatArray(c);
                if (component == boolean.class) return DirectReader.readBooleanArray(c);
                if (component == short.class) return DirectReader.readShortArray(c);
                if (component == byte.class) return DirectReader.readByteArray(c);
                if (component == char.class) return DirectReader.readCharArray(c);
                if (!c.beginArray()) throw FALLBACK;
                List<Object> elements = new ArrayList<>();
                int idx = 0;
                while (c.nextElement()) {
                    try {
                        elements.add(decodeValue(c, s.element, mapper, depth));
                    } catch (JqMapperException e) {
                        if (e.isUserInvocationFailure()) throw e.prependPath(idx);
                        throw FALLBACK;
                    }
                    idx++;
                }
                Object array = java.lang.reflect.Array.newInstance(component, elements.size());
                for (int i = 0; i < elements.size(); i++) {
                    java.lang.reflect.Array.set(array, i, elements.get(i));
                }
                return array;
            }
            case MAP -> {
                if (!c.beginObject()) throw FALLBACK;
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                while (c.nextField()) {
                    String key = c.readObjectKey();
                    if (key == null || map.containsKey(key) || !c.expectColon()) throw FALLBACK;
                    try {
                        map.put(key, decodeValue(c, s.element, mapper, depth));
                    } catch (JqMapperException e) {
                        if (e.isUserInvocationFailure()) throw e.prependPath(key);
                        throw FALLBACK;
                    }
                }
                return map;
            }
            default -> throw FALLBACK;
        }
    }

    /**
     * Decode a nested mapped object with a single mapping resolution:
     * explicit registration first, then one lookup that serves both the
     * generated reader and the reflection plan — else fallback, and the
     * tree path binds the subtree exactly as before.
     */
    private static Object readNested(Class<?> raw, JqValues.JqCursor c, JqMapper mapper, int depth) {
        DirectReader<?> reader = mapper.directReaderFor(raw);
        if (reader == null && !(raw.isPrimitive() || raw.isArray() || raw.isInterface()
                || raw.isEnum() || raw == String.class || raw == Object.class)) {
            Mapping<?> mapping = mapper.getMapping(raw);
            if (mapper.fastPathsAllowed() && mapping instanceof GeneratedMapping<?> gen) {
                reader = gen.directReader();
            } else if (mapping instanceof ClassMapping<?> cm && cm.supportsDirectRead()) {
                return cm.directReadObjectAt(c, mapper, depth + 1);
            }
        }
        if (reader != null) {
            return DirectReader.readElementAt(reader, c, mapper);
        }
        throw FALLBACK;
    }
}
