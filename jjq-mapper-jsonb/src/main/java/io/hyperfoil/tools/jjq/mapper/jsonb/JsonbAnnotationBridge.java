package io.hyperfoil.tools.jjq.mapper.jsonb;

import io.hyperfoil.tools.jjq.mapper.JqField;
import io.hyperfoil.tools.jjq.mapper.JqFormat;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.JqOrder;
import io.hyperfoil.tools.jjq.mapper.NumberFormatConverter;
import io.hyperfoil.tools.jjq.mapper.PolyConfig;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.mapper.spi.MixedProperty;
import io.hyperfoil.tools.jjq.mapper.spi.NumberFormatSpec;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbDateFormat;
import jakarta.json.bind.annotation.JsonbNillable;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbPropertyOrder;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.annotation.JsonbVisibility;
import jakarta.json.bind.config.PropertyVisibilityStrategy;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bridges Jakarta JSON-B annotations into jjq-mapper's annotation system.
 *
 * <p>Supports:</p>
 * <ul>
 *   <li>{@code @JsonbProperty("name")} → field name override</li>
 *   <li>{@code @JsonbNillable} / {@code @JsonbProperty(nillable = true)} → null inclusion</li>
 *   <li>{@code @JsonbTransient} → field exclusion, with getter/setter split</li>
 *   <li>{@code @JsonbCreator} → creator method or constructor</li>
 *   <li>{@code @JsonbTypeInfo} / {@code @JsonbSubtype} → polymorphism</li>
 *   <li>{@code @JsonbPropertyOrder} → serialization order</li>
 *   <li>{@code @JsonbDateFormat} → date/time format (field, accessor, type, package)</li>
 *   <li>{@code @JsonbTypeAdapter} → JsonbAdapter conversion (field, accessor, type, package)</li>
 *   <li>{@code @JsonbVisibility} → custom PropertyVisibilityStrategy</li>
 *   <li>{@code @JsonbNumberFormat} → DecimalFormat string formatting for numeric properties</li>
 * </ul>
 *
 * <p>Register via ServiceLoader (automatic when on classpath) or explicitly:</p>
 * <pre>{@code
 * JqMapper mapper = JqMapper.builder()
 *     .bridge(new JsonbAnnotationBridge())
 *     .build();
 * }</pre>
 *
 * @see AnnotationBridge
 */
public class JsonbAnnotationBridge implements AnnotationBridge {

    private final ConcurrentHashMap<Class<?>, Object> instances = new ConcurrentHashMap<>();

    /** Creates a new JsonbAnnotationBridge. */
    public JsonbAnnotationBridge() {}

    @Override
    public String resolveFieldName(AnnotatedElement element) {
        // Field first, then conventional accessors (JSON-B reads annotations
        // from fields and methods alike — field wins).
        return renameOf(element);
    }

    private static String renameOf(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonbProperty prop = candidate.getAnnotation(JsonbProperty.class);
            if (prop != null && !prop.value().isEmpty()) {
                return prop.value();
            }
        }
        return null;
    }

    @Override
    public boolean isExplicitProperty(AnnotatedElement element) {
        // Bare @JsonbProperty opts non-public accessorless fields in without
        // changing their wire name (mirrors Jackson @JsonProperty).
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate.getAnnotation(JsonbProperty.class) != null) return true;
        }
        return false;
    }

    @Override
    public boolean isIgnored(AnnotatedElement element) {
        // JSON-B §4.3: field-level @JsonbTransient excludes both directions;
        // accessor-level annotations split through skipOnSerialize /
        // skipOnDeserialize. Both accessors transient is a full exclusion.
        if (hasTransientField(element)) return true;
        return hasTransientGetter(element) && hasTransientSetter(element);
    }

    @Override
    public boolean skipOnSerialize(AnnotatedElement element) {
        return hasTransientField(element) || hasTransientGetter(element);
    }

    @Override
    public boolean skipOnDeserialize(AnnotatedElement element) {
        return hasTransientField(element) || hasTransientSetter(element);
    }

    @Override
    public JqInclude.Include resolveInclusion(AnnotatedElement element) {
        if (element instanceof Class<?> type) {
            return resolveClassNillable(type);
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JqInclude.Include inclusion = nillableOn(candidate);
            if (inclusion != null) return inclusion;
        }
        return null;
    }

    /** Same-element nillable rule: @JsonbNillable beats @JsonbProperty on that element. */
    private static JqInclude.Include nillableOn(AnnotatedElement candidate) {
        JsonbNillable nillable = candidate.getAnnotation(JsonbNillable.class);
        if (nillable != null) {
            return nillable.value() ? JqInclude.Include.ALWAYS : JqInclude.Include.NON_NULL;
        }
        JsonbProperty property = candidate.getAnnotation(JsonbProperty.class);
        if (property != null && property.nillable()) {
            return JqInclude.Include.ALWAYS;
        }
        return null;
    }

    /**
     * Class-level nillable resolution: nearest annotated superclass wins,
     * then interfaces, then the declaring package ({@code package-info.java}).
     */
    private static JqInclude.Include resolveClassNillable(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JsonbNillable nillable = level.getAnnotation(JsonbNillable.class);
            if (nillable != null) {
                return nillable.value() ? JqInclude.Include.ALWAYS : JqInclude.Include.NON_NULL;
            }
        }
        for (Class<?> iface : allInterfaces(type)) {
            JsonbNillable nillable = iface.getAnnotation(JsonbNillable.class);
            if (nillable != null) {
                return nillable.value() ? JqInclude.Include.ALWAYS : JqInclude.Include.NON_NULL;
            }
        }
        Package pkg = type.getPackage();
        if (pkg != null) {
            JsonbNillable nillable = pkg.getAnnotation(JsonbNillable.class);
            if (nillable != null) {
                return nillable.value() ? JqInclude.Include.ALWAYS : JqInclude.Include.NON_NULL;
            }
        }
        return null;
    }

    @Override
    public PolyConfig resolvePolymorphism(Class<?> type) {
        JsonbTypeInfo info = type.getAnnotation(JsonbTypeInfo.class);
        if (info == null) return null;
        JsonbSubtype[] subtypes = info.value();
        if (subtypes == null || subtypes.length == 0) return null;
        String key = info.key();
        if (key == null || key.isEmpty()) key = JsonbTypeInfo.DEFAULT_KEY_NAME;
        var wireToSub = new LinkedHashMap<String, Class<?>>();
        for (JsonbSubtype sub : subtypes) {
            if (sub == null || sub.type() == null) {
                throw new JqMapperException("@JsonbTypeInfo on " + type.getName()
                        + ": @JsonbSubtype needs a type");
            }
            String alias = sub.alias();
            if (alias == null || alias.isEmpty()) {
                throw new JqMapperException("@JsonbTypeInfo on " + type.getName()
                        + ": @JsonbSubtype for " + sub.type().getName()
                        + " needs a non-empty alias");
            }
            if (!type.isAssignableFrom(sub.type())) {
                throw new JqMapperException("@JsonbTypeInfo on " + type.getName()
                        + ": subtype " + sub.type().getName()
                        + " is not assignable to the annotated type");
            }
            Class<?> previous = wireToSub.putIfAbsent(alias, sub.type());
            if (previous != null && previous != sub.type()) {
                throw new JqMapperException("@JsonbTypeInfo on " + type.getName()
                        + ": duplicate alias '" + alias + "'");
            }
        }
        return new PolyConfig(key, wireToSub, false);
    }

    @Override
    public JqOrder.Spec resolveOrder(Class<?> type) {
        JsonbPropertyOrder order = inheritedAnnotation(type, JsonbPropertyOrder.class);
        if (order == null) return null;
        String[] names = order.value();
        if (names == null || names.length == 0) return null;
        // JSON-B order names are the original Java property/component names
        // before any renaming; JqOrder takes final wire names.
        JqNaming.Strategy naming = inheritedAnnotation(type, JqNaming.class) != null
                ? inheritedAnnotation(type, JqNaming.class).value()
                : JqNaming.Strategy.IDENTITY;
        List<String> explicit = new ArrayList<>(names.length);
        for (String javaName : names) {
            if (javaName == null || javaName.isEmpty()) continue;
            explicit.add(wireNameFor(type, javaName, naming));
        }
        return new JqOrder.Spec(explicit, false);
    }

    private static String wireNameFor(Class<?> type, String javaName, JqNaming.Strategy naming) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Field field : level.getDeclaredFields()) {
                if (!field.getName().equals(javaName)) continue;
                if (field.isAnnotationPresent(JqField.class)) return javaName;
                JqName jqName = field.getAnnotation(JqName.class);
                if (jqName != null && !jqName.value().isEmpty()) return jqName.value();
                String renamed = renameOf(field);
                if (renamed != null) return renamed;
                return naming.transform(javaName);
            }
        }
        // Getter/setter-only JavaBean property (no backing field).
        String capitalized = Character.toUpperCase(javaName.charAt(0)) + javaName.substring(1);
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Method method : level.getDeclaredMethods()) {
                boolean accessor = (method.getName().equals("get" + capitalized)
                        || method.getName().equals("is" + capitalized))
                        && method.getParameterCount() == 0
                        || method.getName().equals("set" + capitalized)
                        && method.getParameterCount() == 1;
                if (!accessor) continue;
                String renamed = renameOf(method);
                if (renamed != null) return renamed;
                return naming.transform(javaName);
            }
        }
        return javaName;
    }

    @Override
    public JqFormat.Spec resolveFormat(AnnotatedElement element) {
        if (element instanceof Class<?> type) {
            return classDateFormat(type);
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonbDateFormat format = candidate.getAnnotation(JsonbDateFormat.class);
            if (format != null) {
                Class<?> valueType = elementType(element);
                if (valueType != null && !isTemporalType(valueType)) {
                    throw new JqMapperException("@JsonbDateFormat on " + describe(element)
                            + ": patterns need a date/time type (Instant, LocalDate/Time/DateTime,"
                            + " OffsetDateTime, ZonedDateTime)");
                }
                return parseDateFormat(format);
            }
        }
        // Class/package defaults apply to temporal properties only; JSON-B
        // type-level annotations must not fail unrelated string/number fields.
        if (!isTemporalElement(element)) return null;
        Class<?> declaring = getDeclaringClass(element);
        return declaring == null ? null : classDateFormat(declaring);
    }

    /** Nearest @JsonbDateFormat in the type hierarchy, then the package. */
    private static JqFormat.Spec classDateFormat(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JsonbDateFormat format = level.getAnnotation(JsonbDateFormat.class);
            if (format != null) return parseDateFormat(format);
        }
        Package pkg = type.getPackage();
        if (pkg != null) {
            JsonbDateFormat format = pkg.getAnnotation(JsonbDateFormat.class);
            if (format != null) return parseDateFormat(format);
        }
        return null;
    }

    private static JqFormat.Spec parseDateFormat(JsonbDateFormat format) {
        String value = format.value();
        if (value == null || value.isEmpty() || JsonbDateFormat.DEFAULT_FORMAT.equals(value)) {
            return null; // explicit default ISO format (stops wider-scope fallback)
        }
        if (JsonbDateFormat.TIME_IN_MILLIS.equals(value)) {
            throw new JqMapperException("@JsonbDateFormat(\"##time-in-millis\") is not supported:"
                    + " JqFormat is string-pattern only (use an ISO pattern or the mapper's"
                    + " writeDatesAsTimestamps option)");
        }
        String locale = format.locale();
        if (locale == null || JsonbDateFormat.DEFAULT_LOCALE.equals(locale)) {
            locale = "";
        }
        return new JqFormat.Spec(value, "", locale);
    }

    private static boolean isTemporalElement(AnnotatedElement element) {
        Class<?> type = elementType(element);
        return type == null || isTemporalType(type);
    }

    private static boolean isTemporalType(Class<?> type) {
        return type == java.time.Instant.class
                || type == java.time.LocalDate.class
                || type == java.time.LocalTime.class
                || type == java.time.LocalDateTime.class
                || type == java.time.OffsetDateTime.class
                || type == java.time.ZonedDateTime.class;
    }

    protected static Class<?> elementType(AnnotatedElement element) {
        if (element instanceof MixedProperty mix && !mix.propertyElements().isEmpty()) {
            return elementType(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) return rc.getType();
        if (element instanceof Field f) return f.getType();
        if (element instanceof Parameter p) return p.getType();
        if (element instanceof Method m) {
            if (m.getParameterCount() == 0) return m.getReturnType();
            if (m.getParameterCount() == 1) return m.getParameterTypes()[0];
        }
        return null;
    }

    protected static <A extends Annotation> A inheritedAnnotation(Class<?> type, Class<A> annotationType) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            A ann = level.getAnnotation(annotationType);
            if (ann != null) return ann;
        }
        return null;
    }

    // ---- @JsonbTransient direction helpers ----

    private static boolean hasTransientField(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                if (hasTransientField(raw)) return true;
            }
            return false;
        }
        if (element instanceof Field || element instanceof RecordComponent) {
            AnnotatedElement resolved = resolveToField(element);
            if (element.isAnnotationPresent(JsonbTransient.class)) return true;
            return resolved != element && resolved.isAnnotationPresent(JsonbTransient.class);
        }
        return false;
    }

    private static boolean hasTransientGetter(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate instanceof Method method
                    && method.isAnnotationPresent(JsonbTransient.class)
                    && method.getParameterCount() == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasTransientSetter(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate instanceof Method method
                    && method.isAnnotationPresent(JsonbTransient.class)
                    && method.getParameterCount() == 1) {
                return true;
            }
        }
        return false;
    }

    // ---- accessor / element model ----

    /**
     * Annotation-bearing elements for a property: the field itself, then
     * conventional accessors (getter before setter). Mix-ins flatten their
     * property element lists in order.
     */
    protected static List<AnnotatedElement> selfThenAccessors(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            var flattened = new ArrayList<AnnotatedElement>(8);
            for (AnnotatedElement raw : mix.propertyElements()) {
                for (AnnotatedElement stacked : selfThenAccessors(raw)) {
                    if (!flattened.contains(stacked)) flattened.add(stacked);
                }
            }
            return flattened;
        }
        var all = new ArrayList<AnnotatedElement>(4);
        AnnotatedElement field = resolveToField(element);
        if (field != null) all.add(field);
        if (element instanceof RecordComponent && !all.contains(element)) {
            all.add(element);
        }
        if (element instanceof Method || element instanceof Parameter) {
            return all;
        }
        Class<?> declaring = getDeclaringClass(element);
        String fieldName = getFieldName(element);
        if (declaring != null && fieldName != null && !fieldName.isEmpty()) {
            Class<?> fieldType = getFieldType(element);
            for (Method accessor : accessorMethods(declaring, fieldName, fieldType)) {
                if (!all.contains(accessor)) all.add(accessor);
            }
        }
        return all;
    }

    private static List<Method> accessorMethods(Class<?> declaring, String fieldName, Class<?> fieldType) {
        var found = new ArrayList<Method>(3);
        if (declaring.isRecord()) {
            try {
                found.add(declaring.getMethod(fieldName));
            } catch (NoSuchMethodException ignored) {
                // No explicit accessor — field annotations rule alone.
            }
            return found;
        }
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        Method getter = findInHierarchy(declaring, "get" + capitalized, 0);
        if (getter != null) found.add(getter);
        if (fieldType == boolean.class || fieldType == Boolean.class) {
            Method isGetter = findInHierarchy(declaring, "is" + capitalized, 0);
            if (isGetter != null && !found.contains(isGetter)) found.add(isGetter);
        }
        Method setter = findInHierarchy(declaring, "set" + capitalized, 1);
        if (setter != null && !found.contains(setter)) found.add(setter);
        return found;
    }

    private static Method findInHierarchy(Class<?> declaring, String name, int parameterCount) {
        Set<Class<?>> seen = new LinkedHashSet<>();
        List<Class<?>> queue = new ArrayList<>();
        queue.add(declaring);
        for (int i = 0; i < queue.size(); i++) {
            Class<?> level = queue.get(i);
            if (level == null || level == Object.class || !seen.add(level)) continue;
            for (Method method : level.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()
                        || java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                if (method.getName().equals(name)
                        && method.getParameterCount() == parameterCount) {
                    return method;
                }
            }
            if (level.getSuperclass() != null) queue.add(level.getSuperclass());
            for (Class<?> iface : level.getInterfaces()) queue.add(iface);
        }
        return null;
    }

    protected static Class<?> getDeclaringClass(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                Class<?> declaring = getDeclaringClass(raw);
                if (declaring != null) return declaring;
            }
            return null;
        }
        if (element instanceof RecordComponent rc) return rc.getDeclaringRecord();
        if (element instanceof Field f) return f.getDeclaringClass();
        if (element instanceof Method m) return m.getDeclaringClass();
        if (element instanceof Constructor<?> c) return c.getDeclaringClass();
        if (element instanceof Parameter p) {
            return p.getDeclaringExecutable().getDeclaringClass();
        }
        return null;
    }

    protected static String getFieldName(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                String name = getFieldName(raw);
                if (name != null) return name;
            }
            return null;
        }
        if (element instanceof RecordComponent rc) return rc.getName();
        if (element instanceof Field f) return f.getName();
        if (element instanceof Method m) {
            String name = m.getName();
            if (m.getParameterCount() == 0 && name.startsWith("get") && name.length() > 3) {
                return decapitalize(name.substring(3));
            }
            if (m.getParameterCount() == 0 && name.startsWith("is") && name.length() > 2) {
                return decapitalize(name.substring(2));
            }
            if (m.getParameterCount() == 1 && name.startsWith("set") && name.length() > 3) {
                return decapitalize(name.substring(3));
            }
        }
        return null;
    }

    private static String decapitalize(String name) {
        if (name.isEmpty()) return name;
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static Class<?> getFieldType(AnnotatedElement element) {
        if (element instanceof MixedProperty mix && !mix.propertyElements().isEmpty()) {
            return getFieldType(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) return rc.getType();
        if (element instanceof Field f) return f.getType();
        return Object.class;
    }

    /**
     * For RecordComponents, JSON-B annotations land on the underlying field.
     */
    private static AnnotatedElement resolveToField(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            if (mix.propertyElements().isEmpty()) return element;
            return resolveToField(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) {
            try {
                return rc.getDeclaringRecord().getDeclaredField(rc.getName());
            } catch (NoSuchFieldException e) {
                return element;
            }
        }
        return element;
    }

    // ---- Tier 2: @JsonbTypeAdapter / @JsonbVisibility / @JsonbNumberFormat ----

    @Override
    public ValueConverter<?> resolveConverter(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonbTypeAdapter adapter = candidate.getAnnotation(JsonbTypeAdapter.class);
            if (adapter != null) {
                return buildAdapterConverter(adapter.value(), elementType(element),
                        "@JsonbTypeAdapter on " + describe(element));
            }
        }
        return null;
    }

    @Override
    public ValueConverter<?> resolveTypeConverter(Class<?> type) {
        JsonbTypeAdapter adapter = null;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            adapter = level.getAnnotation(JsonbTypeAdapter.class);
            if (adapter != null) break;
        }
        boolean packageLevel = false;
        if (adapter == null) {
            for (Class<?> iface : allInterfaces(type)) {
                adapter = iface.getAnnotation(JsonbTypeAdapter.class);
                if (adapter != null) break;
            }
        }
        if (adapter == null) {
            Package pkg = type.getPackage();
            if (pkg != null) {
                adapter = pkg.getAnnotation(JsonbTypeAdapter.class);
                packageLevel = adapter != null;
            }
        }
        if (adapter == null) return null;
        return buildAdapterConverter(adapter.value(), type,
                "@JsonbTypeAdapter on " + type.getName(), packageLevel);
    }

    protected static List<Class<?>> allInterfaces(Class<?> type) {
        Set<Class<?>> seen = new LinkedHashSet<>();
        List<Class<?>> queue = new ArrayList<>();
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Class<?> iface : level.getInterfaces()) {
                if (seen.add(iface)) queue.add(iface);
            }
        }
        for (int i = 0; i < queue.size(); i++) {
            for (Class<?> parent : queue.get(i).getInterfaces()) {
                if (seen.add(parent)) queue.add(parent);
            }
        }
        return queue;
    }

    private static String describe(AnnotatedElement element) {
        if (element instanceof Field f) return f.getDeclaringClass().getName() + "." + f.getName();
        if (element instanceof RecordComponent rc) {
            return rc.getDeclaringRecord().getName() + "." + rc.getName();
        }
        if (element instanceof Method m) return m.getDeclaringClass().getName() + "." + m.getName();
        if (element instanceof Parameter p) {
            return p.getDeclaringExecutable().getDeclaringClass().getName()
                    + " parameter " + p.getName();
        }
        return String.valueOf(element);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ValueConverter<?> buildAdapterConverter(Class<?> adapterClass, Class<?> expectedOriginal,
            String where) {
        return buildAdapterConverter(adapterClass, expectedOriginal, where, false);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ValueConverter<?> buildAdapterConverter(Class<?> adapterClass, Class<?> expectedOriginal,
            String where, boolean allowMismatch) {
        if (adapterClass == null) {
            throw new JqMapperException(where + ": missing adapter class");
        }
        JsonbAdapter adapter = (JsonbAdapter) instantiate(adapterClass, where);
        return createAdapterConverter(adapter, adapterClass, expectedOriginal, where, allowMismatch);
    }

    /**
     * Wrap an already-instantiated {@link JsonbAdapter} as a jjq mapper
     * converter. Exposed for subclasses (e.g. the JSON-B provider bridge)
     * adding programmatic config adapters alongside annotations.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    protected ValueConverter<?> createAdapterConverter(JsonbAdapter adapter, Class<?> adapterClass,
            Class<?> expectedOriginal, String where, boolean allowMismatch) {
        Type[] typeArgs = resolveAdapterTypeArguments(adapterClass);
        if (typeArgs == null) {
            throw new JqMapperException(where + ": adapter " + adapterClass.getName()
                    + " must declare concrete JsonbAdapter<Original, Adapted> type arguments");
        }
        Type originalType = typeArgs[0];
        Type adaptedType = typeArgs[1];
        Class<?> adaptedClass = rawClass(adaptedType);
        Class<?> originalClass = rawClass(originalType);
        if (expectedOriginal != null
                && !boxed(originalClass).isAssignableFrom(boxed(expectedOriginal))) {
            if (allowMismatch) return null;
            throw new JqMapperException(where + ": adapter Original type "
                    + originalClass.getName() + " does not match " + expectedOriginal.getName());
        }
        TypeConverter.Kind adaptedKind = TypeConverter.resolveKind(adaptedClass, adaptedType);
        String adapterName = adapterClass.getName();
        return new ValueConverter<Object>() {
            @Override
            public Object fromJqValue(JqValue value) {
                return fromJqValue(value, null);
            }

            @Override
            public Object fromJqValue(JqValue value, io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {
                if (value == null || value instanceof JqNull) return null;
                Object adapted = TypeConverter.convert(value, adaptedKind, adaptedClass,
                        adaptedType, mapper);
                try {
                    return adapter.adaptFromJson(adapted);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new JqMapperException(where + ": " + adapterName
                            + ".adaptFromJson failed (" + e.getMessage() + ")", e);
                }
            }

            @Override
            public JqValue toJqValue(Object value) {
                return toJqValue(value, null);
            }

            @Override
            public JqValue toJqValue(Object value, io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {
                if (value == null) return JqNull.NULL;
                Object adapted;
                try {
                    adapted = adapter.adaptToJson(value);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new JqMapperException(where + ": " + adapterName
                            + ".adaptToJson failed (" + e.getMessage() + ")", e);
                }
                return TypeConverter.toJqValue(adapted, mapper);
            }
        };
    }

    protected Object instantiate(Class<?> type, String where) {
        Object cached = instances.get(type);
        if (cached != null) return cached;
        try {
            Constructor<?> ctor = type.getDeclaredConstructor();
            if (!java.lang.reflect.Modifier.isPublic(type.getModifiers())
                    || !java.lang.reflect.Modifier.isPublic(ctor.getModifiers())) {
                ctor.setAccessible(true);
            }
            Object created = ctor.newInstance();
            Object previous = instances.putIfAbsent(type, created);
            return previous != null ? previous : created;
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new JqMapperException(where + ": cannot instantiate " + type.getName()
                    + " (needs an accessible no-arg constructor)", e);
        }
    }

    protected static Type[] resolveAdapterTypeArguments(Class<?> adapterClass) {
        Map<TypeVariable<?>, Type> env = new HashMap<>();
        Type found = findJsonbAdapterType(adapterClass, env);
        if (!(found instanceof ParameterizedType pt)) return null;
        Type[] args = pt.getActualTypeArguments();
        if (args.length != 2
                || !isConcreteAdapterType(args[0])
                || !isConcreteAdapterType(args[1])) {
            return null;
        }
        Type original = resolveType(args[0], env);
        Type adapted = resolveType(args[1], env);
        if (rawClass(original) == null || rawClass(adapted) == null) return null;
        return new Type[]{original, adapted};
    }

    private static boolean isConcreteAdapterType(Type type) {
        if (type instanceof Class<?>) return true;
        if (type instanceof ParameterizedType pt) {
            for (Type arg : pt.getActualTypeArguments()) {
                if (!isConcreteAdapterType(arg)) return false;
            }
            return true;
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            return isConcreteAdapterType(array.getGenericComponentType());
        }
        return false; // TypeVariable, WildcardType, unresolved
    }

    private static Type findJsonbAdapterType(Type current, Map<TypeVariable<?>, Type> env) {
        Class<?> raw = rawClass(current);
        if (raw == null) return null;
        if (current instanceof ParameterizedType pt) {
            TypeVariable<?>[] variables = raw.getTypeParameters();
            Type[] arguments = pt.getActualTypeArguments();
            for (int i = 0; i < variables.length && i < arguments.length; i++) {
                env.put(variables[i], resolveType(arguments[i], env));
            }
        }
        if (raw == JsonbAdapter.class) return current;
        for (Type iface : raw.getGenericInterfaces()) {
            Type substituted = substitute(iface, env);
            Type found = findJsonbAdapterType(substituted, new HashMap<>(env));
            if (found != null) return found;
        }
        Type superclass = raw.getGenericSuperclass();
        if (superclass != null) {
            return findJsonbAdapterType(substitute(superclass, env), new HashMap<>(env));
        }
        return null;
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> env) {
        if (type instanceof TypeVariable<?> variable) {
            Type bound = env.get(variable);
            return bound != null ? bound : variable;
        }
        if (type instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            Type[] mapped = new Type[args.length];
            boolean changed = false;
            for (int i = 0; i < args.length; i++) {
                mapped[i] = substitute(args[i], env);
                changed |= mapped[i] != args[i];
            }
            if (!changed) return pt;
            return new SimpleParameterizedType(rawClass(pt), mapped);
        }
        if (type instanceof WildcardType wildcard) {
            Type[] upper = wildcard.getUpperBounds();
            if (upper.length > 0) return substitute(upper[0], env);
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            Type component = substitute(array.getGenericComponentType(), env);
            if (component instanceof Class<?> c && c != null) {
                return java.lang.reflect.Array.newInstance(c, 0).getClass();
            }
        }
        return type;
    }

    private static Type resolveType(Type type, Map<TypeVariable<?>, Type> env) {
        if (type instanceof TypeVariable<?> variable) {
            Type bound = env.get(variable);
            return bound != null ? bound : (variable.getBounds().length > 0
                    ? variable.getBounds()[0] : Object.class);
        }
        if (type instanceof WildcardType wildcard) {
            Type[] lower = wildcard.getLowerBounds();
            if (lower.length > 0) return lower[0];
            Type[] upper = wildcard.getUpperBounds();
            return upper.length > 0 ? upper[0] : Object.class;
        }
        if (type instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            Type[] mapped = new Type[args.length];
            for (int i = 0; i < args.length; i++) mapped[i] = resolveType(args[i], env);
            return new SimpleParameterizedType(rawClass(pt), mapped);
        }
        return type;
    }

    private static final class SimpleParameterizedType implements ParameterizedType {
        private final Class<?> raw;
        private final Type[] args;

        SimpleParameterizedType(Class<?> raw, Type[] args) {
            this.raw = raw;
            this.args = args;
        }

        @Override public Type[] getActualTypeArguments() { return args.clone(); }
        @Override public Type getRawType() { return raw; }
        @Override public Type getOwnerType() { return null; }
    }

    protected static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> c) return c;
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) return c;
        if (type instanceof WildcardType wildcard && wildcard.getUpperBounds().length > 0) {
            return rawClass(wildcard.getUpperBounds()[0]);
        }
        if (type instanceof TypeVariable<?> variable && variable.getBounds().length > 0) {
            return rawClass(variable.getBounds()[0]);
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            Class<?> component = rawClass(array.getGenericComponentType());
            return component == null ? null : java.lang.reflect.Array.newInstance(component, 0).getClass();
        }
        return null;
    }

    protected static Class<?> boxed(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        if (type == char.class) return Character.class;
        return type;
    }

    @Override
    public NumberFormatSpec resolveNumberFormat(AnnotatedElement element) {
        if (element instanceof Class<?> type) {
            return classNumberFormat(type);
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonbNumberFormat format = candidate.getAnnotation(JsonbNumberFormat.class);
            if (format != null) return numberFormatSpec(format);
        }
        Class<?> elementType = elementType(element);
        if (elementType != null && !isNumericType(elementType)) return null;
        Class<?> declaring = getDeclaringClass(element);
        return declaring == null ? null : classNumberFormat(declaring);
    }

    private static NumberFormatSpec numberFormatSpec(JsonbNumberFormat format) {
        String pattern = format.value();
        if (pattern == null || pattern.equals("##default")) pattern = "";
        String locale = format.locale();
        if (locale == null || locale.equals("##default")) locale = "";
        return new NumberFormatSpec(pattern, locale);
    }

    private static NumberFormatSpec classNumberFormat(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JsonbNumberFormat format = level.getAnnotation(JsonbNumberFormat.class);
            if (format != null) return numberFormatSpec(format);
        }
        Package pkg = type.getPackage();
        if (pkg != null) {
            JsonbNumberFormat format = pkg.getAnnotation(JsonbNumberFormat.class);
            if (format != null) return numberFormatSpec(format);
        }
        return null;
    }

    protected static boolean isNumericType(Class<?> type) {
        return type == byte.class || type == Byte.class
                || type == short.class || type == Short.class
                || type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == float.class || type == Float.class
                || type == double.class || type == Double.class
                || type == java.math.BigInteger.class || type == java.math.BigDecimal.class;
    }

    @Override
    public Boolean resolveFieldVisibility(Class<?> mappedType, AnnotatedElement element) {
        PropertyVisibilityStrategy strategy = visibilityStrategy(mappedType);
        if (strategy == null) return null;
        Field field = fieldOf(element);
        if (field == null) return null;
        return strategy.isVisible(field);
    }

    @Override
    public Boolean resolveMethodVisibility(Class<?> mappedType, AnnotatedElement element) {
        PropertyVisibilityStrategy strategy = visibilityStrategy(mappedType);
        if (strategy == null) return null;
        Method method = methodOf(element);
        if (method == null) return null;
        return strategy.isVisible(method);
    }

    protected static Field fieldOf(AnnotatedElement element) {
        if (element instanceof Field f) return f;
        if (element instanceof RecordComponent rc) {
            AnnotatedElement resolved = resolveToField(rc);
            if (resolved instanceof Field f) return f;
        }
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                Field found = fieldOf(raw);
                if (found != null) return found;
            }
        }
        return null;
    }

    protected static Method methodOf(AnnotatedElement element) {
        if (element instanceof Method m) return m;
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                Method found = methodOf(raw);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Override
    public boolean supportsTypeConverters() {
        return true;
    }

    @Override
    public boolean hasVisibilityStrategy(Class<?> type) {
        return findVisibility(type) != null;
    }

    private PropertyVisibilityStrategy visibilityStrategy(Class<?> type) {
        JsonbVisibility visibility = findVisibility(type);
        if (visibility == null) return null;
        return (PropertyVisibilityStrategy) instantiate(visibility.value(),
                "@JsonbVisibility on " + type.getName());
    }

    private static JsonbVisibility findVisibility(Class<?> type) {
        JsonbVisibility visibility = null;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            visibility = level.getAnnotation(JsonbVisibility.class);
            if (visibility != null) return visibility;
        }
        for (Class<?> iface : allInterfaces(type)) {
            visibility = iface.getAnnotation(JsonbVisibility.class);
            if (visibility != null) return visibility;
        }
        Package pkg = type.getPackage();
        return pkg == null ? null : pkg.getAnnotation(JsonbVisibility.class);
    }

    @Override
    public java.lang.reflect.Executable resolveJsonCreator(Class<?> type) {
        for (Method m : type.getDeclaredMethods()) {
            if (m.isAnnotationPresent(JsonbCreator.class)
                    && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                return m;
            }
        }
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (c.isAnnotationPresent(JsonbCreator.class)) return c;
        }
        return null;
    }

    @Override
    public JqNaming.Strategy resolveNaming(Class<?> type) {
        // JSON-B doesn't have a naming strategy annotation
        return null;
    }

    /**
     * Every JSON-B annotation this bridge reads (issue #279): build-time
     * pre-filtering classloads a candidate only when one of these appears
     * in its Jandex class info. Must stay a superset of the annotations
     * referenced above — see {@link AnnotationBridge#annotationNames()}.
     */
    @Override
    public Set<String> annotationNames() {
        return Set.of(
                "jakarta.json.bind.annotation.JsonbCreator",
                "jakarta.json.bind.annotation.JsonbDateFormat",
                "jakarta.json.bind.annotation.JsonbNillable",
                "jakarta.json.bind.annotation.JsonbNumberFormat",
                "jakarta.json.bind.annotation.JsonbProperty",
                "jakarta.json.bind.annotation.JsonbPropertyOrder",
                "jakarta.json.bind.annotation.JsonbSubtype",
                "jakarta.json.bind.annotation.JsonbTransient",
                "jakarta.json.bind.annotation.JsonbTypeAdapter",
                "jakarta.json.bind.annotation.JsonbTypeInfo",
                "jakarta.json.bind.annotation.JsonbVisibility");
    }
}
