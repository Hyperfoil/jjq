package io.hyperfoil.tools.jjq.mapper;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * Immutable build-time description of how one Java type serializes to JSON.
 *
 * <p>Compiled once from {@link ClassMapping}'s reflective introspection under
 * a probe {@link JqMapper} (matching the runtime bridge's exact ordering,
 * inclusion, naming, and floating-point rules) so build-time code generators
 * such as Quarkus JSON-B augmentation can emit zero-reflection
 * {@link GeneratedMapping} bytecode without drifting from runtime semantics.</p>
 */
public final class SerializationSchema {

    /**
     * Serialization descriptor for a single property.
     *
     * @param javaName    the Java field/component name
     * @param wireName    the JSON property name
     * @param javaType    the declared Java type
     * @param genericType the generic type
     * @param kind        the pre-resolved conversion kind
     * @param inclusion   the effective serialization inclusion policy
     * @param getter      the direct non-private 0-arg getter method, or null when field access applies
     * @param field       the direct non-private field, or null when getter access applies
     */
    public record Field(String javaName, String wireName, Class<?> javaType, Type genericType,
                        TypeConverter.Kind kind, JqInclude.Include inclusion,
                        Method getter, java.lang.reflect.Field field) {
    }

    private final Class<?> targetType;
    private final List<Field> fields;
    private final boolean eligibleForDirectMapping;
    private final boolean flatScalar;
    private final boolean preserveFloatingDecimal;

    private SerializationSchema(Class<?> targetType, List<Field> fields,
                                boolean eligibleForDirectMapping, boolean flatScalar,
                                boolean preserveFloatingDecimal) {
        this.targetType = targetType;
        this.fields = List.copyOf(fields);
        this.eligibleForDirectMapping = eligibleForDirectMapping;
        this.flatScalar = flatScalar;
        this.preserveFloatingDecimal = preserveFloatingDecimal;
    }

    /**
     * Compile the serialization schema for a concrete class under {@code mapper}.
     *
     * @param type   the mapped Java class
     * @param mapper the probe mapper supplying bridges and defaults
     * @return the immutable serialization schema
     */
    public static SerializationSchema forType(Class<?> type, JqMapper mapper) {
        if (type == null || type.isPrimitive() || type.isArray() || type.isInterface()
                || type.isEnum() || Modifier.isAbstract(type.getModifiers())
                || Modifier.isPrivate(type.getModifiers())
                || TypeConverter.isJdkClass(type)
                || io.hyperfoil.tools.jjq.value.JqValue.class.isAssignableFrom(type)) {
            return ineligible(type, mapper);
        }
        if (mapper.registeredConverter(type) != null
                || (mapper.hasBridgeTypeConverters() && mapper.bridgeTypeConverterFor(type) != null)) {
            return ineligible(type, mapper);
        }
        if (KeyPolyMapping.resolveKeyConfig(type) != null
                || PolyMapping.resolvePolyConfig(type, mapper.bridges()) != null) {
            return ineligible(type, mapper);
        }
        PolySerInfo member = PolyMapping.resolvePolyMember(type, mapper.bridges());
        if (member != null) {
            return ineligible(type, mapper);
        }
        ClassMapping<?> mapping = type.isRecord()
                ? ClassMapping.forRecord(type, mapper.mixInFor(type), mapper.bridges(), null,
                        mapper.mappingDefaults())
                : ClassMapping.forClass(type, mapper.mixInFor(type), mapper.bridges(), null,
                        mapper.mappingDefaults());
        if (!mapping.isDirectSerializeEligible() || mapping.hasValueAccessor()
                || mapping.isEmptyBean() || mapping.hasBridgeVisibility()
                || mapping.idInfo() != null) {
            return ineligible(type, mapper);
        }
        FieldMapping[] serFields = mapping.serFields();
        List<Field> outFields = new ArrayList<>(serFields.length);
        for (FieldMapping fm : serFields) {
            if (fm.isIgnored() || fm.skipSerialize()) continue;
            if (fm.hasSerializingCustomConverter() || fm.hasFormatter() || fm.isStringShaped()
                    || fm.isRawValue() || fm.isGeneric()
                    || fm.views() != null || fm.unwrapped() != null) {
                return ineligible(type, mapper);
            }
            if (fm.inclusion() != JqInclude.Include.ALWAYS
                    && fm.inclusion() != JqInclude.Include.NON_NULL) {
                return ineligible(type, mapper);
            }
            if (!isSupportedKind(fm.conversionKind())) {
                return ineligible(type, mapper);
            }
            if (mapper.hasRegisteredConverters() && mapper.registeredConverter(fm.type()) != null) {
                return ineligible(type, mapper);
            }
            if (mapper.hasBridgeTypeConverters()) {
                ValueConverter<?> bc = mapper.bridgeTypeConverterFor(fm.type());
                if (bc != null && bc.supportsSerialization()) {
                    return ineligible(type, mapper);
                }
            }
            if (io.hyperfoil.tools.jjq.value.JqValues.cleanUtf8Key(fm.jsonName()) == null) {
                return ineligible(type, mapper);
            }
            Method getter = resolveAccessibleGetter(type, fm.name(), fm.type());
            java.lang.reflect.Field field = getter == null
                    ? resolveAccessibleField(type, fm.name(), fm.type()) : null;
            if (getter == null && field == null) {
                return ineligible(type, mapper);
            }
            outFields.add(new Field(fm.name(), fm.jsonName(), fm.type(), fm.genericType(),
                    fm.conversionKind(), fm.inclusion(), getter, field));
        }
        return new SerializationSchema(type, outFields, !outFields.isEmpty(),
                mapping.isFlatScalar(), mapper.preserveFloatingDecimal());
    }

    private static SerializationSchema ineligible(Class<?> type, JqMapper mapper) {
        return new SerializationSchema(type, List.of(), false, false,
                mapper != null && mapper.preserveFloatingDecimal());
    }

    private static boolean isSupportedKind(TypeConverter.Kind kind) {
        return switch (kind) {
            case STRING, BOOLEAN, INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, CHAR,
                 BIG_DECIMAL, BIG_INTEGER,
                 INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
                 OFFSET_DATE_TIME, ZONED_DATE_TIME, YEAR, YEAR_MONTH,
                 MONTH_DAY, OFFSET_TIME, UUID, DURATION, PERIOD,
                 ZONE_ID, ZONE_OFFSET, URI, URL,
                 BYTE_ARRAY, BYTE_BUFFER,
                 RECORD, DEFAULT, LIST, SET, MAP, OPTIONAL -> true;
            default -> false;
        };
    }

    private static Method resolveAccessibleGetter(Class<?> type, String name, Class<?> expectedType) {
        if (type.isRecord()) {
            try {
                Method accessor = type.getDeclaredMethod(name);
                if (isDirectlyAccessible(accessor.getModifiers(), accessor.getDeclaringClass(), type)
                        && accessor.getReturnType() == expectedType) {
                    return accessor;
                }
            } catch (NoSuchMethodException ignored) {
                // fall through
            }
        }
        String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        String getName = "get" + cap;
        String isName = (expectedType == boolean.class || expectedType == Boolean.class)
                ? "is" + cap : null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) continue;
                String mn = m.getName();
                if (!mn.equals(getName) && (isName == null || !mn.equals(isName))) continue;
                if (m.getReturnType() != expectedType) continue;
                if (isDirectlyAccessible(m.getModifiers(), m.getDeclaringClass(), type)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static java.lang.reflect.Field resolveAccessibleField(Class<?> type, String name,
            Class<?> expectedType) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType() == expectedType
                        && isDirectlyAccessible(f.getModifiers(), f.getDeclaringClass(), type)) {
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // check superclass
            }
        }
        return null;
    }

    private static boolean isDirectlyAccessible(int mods, Class<?> declaring, Class<?> target) {
        if (Modifier.isPublic(mods)) {
            return Modifier.isPublic(declaring.getModifiers())
                    || declaring.getPackageName().equals(target.getPackageName());
        }
        if (Modifier.isPrivate(mods)) return false;
        return declaring.getPackageName().equals(target.getPackageName());
    }

    /** The mapped Java class. */
    public Class<?> targetType() { return targetType; }

    /** Serialized fields in exact output wire order. */
    public List<Field> fields() { return fields; }

    /** True when build-time bytecode serialization mapping generation can serve this type. */
    public boolean eligibleForDirectMapping() { return eligibleForDirectMapping; }

    /** True when all serialized fields are non-recursive scalars (cycle-safe to skip tracking). */
    public boolean flatScalar() { return flatScalar; }

    /** True when floating-point numbers preserve {@code .0} Java spelling (JSON-B). */
    public boolean preserveFloatingDecimal() { return preserveFloatingDecimal; }
}
