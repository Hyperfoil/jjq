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

    /** Per-slot decode plan: one bound wire name and how to decode its value. */
    private static final class Slot {
        final FieldMapping field;        // writeValue target (POJO) and constructor index (records)
        final TypeConverter.Kind kind;   // pre-resolved decode strategy
        final Class<?> raw;              // declared type (component type for ARRAY)
        final Type genericType;          // declared generic type (element extraction)
        final Slot element;              // inner plan for OPTIONAL/LIST/SET/MAP/ARRAY
        final Object nullDefault;        // value for JSON null (and POJO-absent initialization)
        final boolean required;

        Slot(FieldMapping field, TypeConverter.Kind kind, Class<?> raw, Type genericType,
             Slot element, Object nullDefault, boolean required) {
            this.field = field;
            this.kind = kind;
            this.raw = raw;
            this.genericType = genericType;
            this.element = element;
            this.nullDefault = nullDefault;
            this.required = required;
        }
    }

    private final Class<?> type;
    private final Slot[] slots;
    private final byte[][] keys;
    private final int[] hashes;
    /** Slot probe table for wide readers; null unless keys exceed the threshold. */
    private final int[] tableSlots;
    /** Record spreader over Object[] (null for the POJO no-arg + setters path). */
    private final MethodHandle spreader;
    /** POJO no-arg constructor (null on the record path). */
    private final MethodHandle noArgConstructor;

    private ReflectionDirectRead(Class<?> type, Slot[] slots, byte[][] keys, int[] hashes,
                                 int[] tableSlots, MethodHandle spreader, MethodHandle noArgConstructor) {
        this.type = type;
        this.slots = slots;
        this.keys = keys;
        this.hashes = hashes;
        this.tableSlots = tableSlots;
        this.spreader = spreader;
        this.noArgConstructor = noArgConstructor;
    }

    /**
     * Build the plan for a mapping's deserialization fields, or null when
     * any bound field needs machinery the cursor cannot express (callers
     * pre-gate builders, delegating creators, identity, any-setters and
     * polymorphic membership).
     *
     * @param type     the mapped type (error labels)
     * @param deser    the deserialization fields in binding order
     * @param pojo     true for the no-arg + setters construction path
     * @param spreader the record/creator spreader (null on the POJO path)
     * @param noArg    the POJO no-arg constructor (null on the record path)
     * @param required required wire names (absent keys fail binding)
     */
    static ReflectionDirectRead create(Class<?> type, FieldMapping[] deser, boolean pojo,
                                       MethodHandle spreader, MethodHandle noArg,
                                       Set<String> required) {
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
                    || field.hasCustomConverter() || field.hasFormatter()) {
                return null;
            }
            Slot slot = buildSlot(field, field.type(), field.genericType(), 0);
            if (slot == null) return null;
            slotList.add(slot);
        }
        if (slotList.size() > MAX_SLOTS) return null;
        // Every required wire must land on a slot, else the plan would skip
        // a check the tree performs (e.g. required on an ignored field).
        if (!required.isEmpty()) {
            for (String wire : required) {
                boolean found = false;
                for (Slot slot : slotList) {
                    if (slot.field.jsonName().equals(wire)) {
                        found = true;
                        break;
                    }
                }
                if (!found) return null;
            }
        }
        int n = slotList.size();
        Slot[] slots = slotList.toArray(new Slot[0]);
        if (!required.isEmpty()) {
            for (int i = 0; i < n; i++) {
                if (required.contains(slots[i].field.jsonName())) {
                    slots[i] = new Slot(slots[i].field, slots[i].kind, slots[i].raw,
                            slots[i].genericType, slots[i].element, slots[i].nullDefault, true);
                }
            }
        }
        byte[][] keys = new byte[n][];
        int[] hashes = new int[n];
        for (int i = 0; i < n; i++) {
            keys[i] = slots[i].field.jsonName().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            hashes[i] = JqValues.hashFieldName(keys[i], 0, keys[i].length);
        }
        int[] tableSlots = n > KEY_TABLE_ABOVE_KEYS ? JqValues.buildKeySlots(keys, hashes) : null;
        return new ReflectionDirectRead(type, slots, keys, hashes, tableSlots, spreader, noArg);
    }

    /**
     * Resolve one slot's decode plan. Returns null for kinds the cursor
     * cannot decode (JQ_VALUE, unknown types) or declared collection
     * shapes whose concrete binding the plan does not replicate.
     */
    private static Slot buildSlot(FieldMapping field, Class<?> raw, Type generic, int depth) {
        if (depth > MAX_ELEMENT_DEPTH) return null;
        TypeConverter.Kind kind = TypeConverter.resolveKind(raw, generic);
        Slot element;
        switch (kind) {
            case STRING, INT, LONG, DOUBLE, FLOAT, BOOLEAN, SHORT, BYTE, CHAR,
                    BIG_DECIMAL, BIG_INTEGER, UUID, ENUM, URI, URL,
                    INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME, OFFSET_DATE_TIME,
                    ZONED_DATE_TIME, DURATION, PERIOD, YEAR, YEAR_MONTH, MONTH_DAY,
                    OFFSET_TIME, ZONE_ID, ZONE_OFFSET, RECORD -> element = null;
            case OPTIONAL -> {
                Type inner = typeArgument(generic, 0);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1);
            }
            case LIST, SET -> {
                if (raw != List.class && raw != ArrayList.class && raw != java.util.Collection.class
                        && raw != Iterable.class
                        && (kind != TypeConverter.Kind.SET || (raw != Set.class
                        && raw != LinkedHashSet.class && raw != HashSet.class))) {
                    return null; // LinkedList/Queue/TreeSet/EnumSet/custom shapes keep the tree path
                }
                Type inner = typeArgument(generic, 0);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1);
            }
            case MAP -> {
                if (raw != java.util.Map.class && raw != LinkedHashMap.class && raw != HashMap.class) {
                    return null; // sorted/custom map shapes keep the tree path
                }
                Type inner = typeArgument(generic, 1);
                element = buildSlot(null, TypeConverter.rawClass(inner), inner, depth + 1);
            }
            case ARRAY -> {
                Class<?> component = raw.getComponentType();
                element = buildSlot(null, component, component, depth + 1);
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
        return new Slot(field, kind, raw, generic, element, nullDefault, false);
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
        JqValues.JqCursor c = JqValues.strictCursor(json);
        if (!c.beginDocument()) throw FALLBACK;
        return readObjectAt(c, mapper, true);
    }

    /**
     * Decode one object at the cursor's current position: the field loop,
     * required checks and construction, minus the document framing
     * (nested values pass {@code checkEnd = false}).
     */
    Object readObjectAt(JqValues.JqCursor c, JqMapper mapper, boolean checkEnd) {
        if (!c.beginObject()) throw FALLBACK;
        Slot[] slots = this.slots;
        int n = slots.length;
        Object[] values = new Object[n];
        for (int i = 0; i < n; i++) values[i] = slots[i].nullDefault;
        long seen = 0L;
        while (c.nextField()) {
            int k = tableSlots != null
                    ? c.fieldIndexTable(keys, hashes, tableSlots)
                    : c.fieldIndexHashed(keys, hashes);
            if (k < 0) {
                if (k == JqValues.JqCursor.UNKNOWN_FIELD
                        && !mapper.isFailOnUnknownProperties()
                        && c.skipUnknownField()) {
                    continue;
                }
                throw FALLBACK;
            }
            long bit = 1L << k;
            if ((seen & bit) != 0L) throw FALLBACK; // duplicates: the tree applies its policy
            seen |= bit;
            if (!c.expectColon()) throw FALLBACK;
            try {
                values[k] = decodeValue(c, slots[k], mapper);
            } catch (RuntimeException e) {
                // Conversion failures (bridge kinds) fall back so the tree
                // path reports them with its own ordering and paths.
                throw FALLBACK;
            }
        }
        if (checkEnd && !c.endInput()) throw FALLBACK;
        for (int i = 0; i < n; i++) {
            if (slots[i].required && (seen & (1L << i)) == 0L) {
                String wire = slots[i].field.jsonName();
                throw new JqMapperException("Missing required field \"" + wire + "\" for "
                        + type.getSimpleName()).prependPath(wire);
            }
        }
        if (spreader != null) {
            Object[] args = new Object[n];
            for (int i = 0; i < n; i++) {
                args[slots[i].field.constructorIndex()] = values[i];
            }
            try {
                return spreader.invoke(args);
            } catch (Throwable t) {
                throw FALLBACK; // the tree re-runs and wraps identically
            }
        }
        Object instance;
        try {
            instance = noArgConstructor.invoke();
        } catch (Throwable t) {
            throw FALLBACK;
        }
        for (int i = 0; i < n; i++) {
            if ((seen & (1L << i)) != 0L) {
                slots[i].field.writeValue(instance, values[i]);
            }
        }
        return instance;
    }

    /** Decode one value (object field, array element or map value) per the slot's plan. */
    private static Object decodeValue(JqValues.JqCursor c, Slot s, JqMapper mapper) {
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
                return DirectReader.readShort(c);
            }
            case BYTE -> {
                return DirectReader.readByte(c);
            }
            case CHAR -> {
                return DirectReader.readChar(c);
            }
            case BOOLEAN -> {
                if ((pk != JqValues.JqCursor.ValueKind.TRUE && pk != JqValues.JqCursor.ValueKind.FALSE)
                        || !c.readBoolean()) throw FALLBACK;
                return c.booleanValue();
            }
            case BIG_DECIMAL -> {
                return DirectReader.readBigDecimal(c);
            }
            case BIG_INTEGER -> {
                return DirectReader.readBigInteger(c);
            }
            case UUID -> {
                return DirectReader.readUuid(c);
            }
            case INSTANT -> {
                return DirectReader.readInstant(c);
            }
            case LOCAL_DATE -> {
                return DirectReader.readLocalDate(c);
            }
            case LOCAL_TIME -> {
                return DirectReader.readLocalTime(c);
            }
            case LOCAL_DATE_TIME -> {
                return DirectReader.readLocalDateTime(c);
            }
            case OFFSET_DATE_TIME -> {
                return DirectReader.readOffsetDateTime(c);
            }
            case ZONED_DATE_TIME -> {
                return DirectReader.readZonedDateTime(c);
            }
            case DURATION -> {
                return DirectReader.readDuration(c);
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
                return java.util.Optional.ofNullable(decodeValue(c, s.element, mapper));
            }
            case RECORD -> {
                return readNested(s.raw, c, mapper);
            }
            case LIST, SET -> {
                if (!c.beginArray()) throw FALLBACK;
                java.util.Collection<Object> coll = s.kind == TypeConverter.Kind.SET
                        ? (s.raw == HashSet.class ? new HashSet<>() : new LinkedHashSet<>())
                        : new ArrayList<>();
                while (c.nextElement()) {
                    coll.add(decodeValue(c, s.element, mapper));
                }
                return coll;
            }
            case ARRAY -> {
                if (!c.beginArray()) throw FALLBACK;
                List<Object> elements = new ArrayList<>();
                while (c.nextElement()) {
                    elements.add(decodeValue(c, s.element, mapper));
                }
                Object array = java.lang.reflect.Array.newInstance(s.raw.getComponentType(), elements.size());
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
                    map.put(key, decodeValue(c, s.element, mapper));
                }
                return map;
            }
            default -> throw FALLBACK;
        }
    }

    /**
     * Decode a nested mapped object: generated readers first (build-time
     * wiring), then an eligible reflection plan, else fallback — the tree
     * path then binds the subtree exactly as before.
     */
    private static Object readNested(Class<?> raw, JqValues.JqCursor c, JqMapper mapper) {
        DirectReader<?> generated = mapper.resolveDirectReader(raw);
        if (generated != null) {
            return DirectReader.readElementAt(generated, c, mapper);
        }
        if (mapper.getMapping(raw) instanceof ClassMapping<?> cm && cm.supportsDirectRead()) {
            return cm.directReadObjectAt(c, mapper);
        }
        throw FALLBACK;
    }
}
