package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.mapper.JqFormat;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.JqOrder;
import io.hyperfoil.tools.jjq.mapper.NumberFormatConverter;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.mapper.jsonb.JsonbAnnotationBridge;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.mapper.spi.MixedProperty;
import io.hyperfoil.tools.jjq.mapper.spi.NumberFormatSpec;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbDateFormat;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbPropertyOrder;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.annotation.JsonbVisibility;
import jakarta.json.bind.config.BinaryDataStrategy;
import jakarta.json.bind.config.PropertyNamingStrategy;
import jakarta.json.bind.config.PropertyOrderStrategy;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.spi.JsonProvider;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.DecimalFormat;
import java.text.ParsePosition;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalQueries;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Full Jakarta JSON-B 3.0 bridge used by {@link JjqJsonb}. Extends the
 * annotation-only {@link JsonbAnnotationBridge} with configuration-driven
 * naming, ordering, visibility, date/number/binary/JSON-P conversion,
 * programmatic adapters/serializers/deserializers, and JSON-B validation
 * rules.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class JjqJsonbBridge extends JsonbAnnotationBridge {

    private final Map<String, Object> properties;
    private final JsonProvider configuredProvider;

    private final PropertyNamingStrategy namingStrategy;
    private final String orderStrategy;
    private final PropertyVisibilityStrategy configuredVisibility;
    private final String configuredDateFormat;
    private final Locale configuredLocale;
    private final String binaryStrategy;
    private final boolean strictIJSON;
    private final boolean creatorParametersRequired;

    private final Map<Class<?>, JsonbAdapter<?, ?>> configAdapters = new LinkedHashMap<>();
    private final Map<Class<?>, JsonbSerializer<?>> configSerializers = new LinkedHashMap<>();
    private final Map<Class<?>, JsonbDeserializer<?>> configDeserializers = new LinkedHashMap<>();

    private final ConcurrentHashMap<Class<?>, Object> instances = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, Object> converterCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, ValueConverter<?>> adapterConverters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, ValueConverter<?>> serializerConverters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, Object> numberFormatCache = new ConcurrentHashMap<>();
    private static final Object NO_CONVERTER = new Object();

    private static final class ComponentCreators {
        static final List<JjqJsonbComponentCreator> LIST = load();

        private static List<JjqJsonbComponentCreator> load() {
            List<JjqJsonbComponentCreator> out = new ArrayList<>();
            try {
                for (JjqJsonbComponentCreator creator : ServiceLoader.load(
                        JjqJsonbComponentCreator.class, JjqJsonbBridge.class.getClassLoader())) {
                    out.add(creator);
                }
            } catch (java.util.ServiceConfigurationError ignored) {
                // No integration hook; reflection fallback still applies.
            }
            return List.copyOf(out);
        }
    }

    @Override
    protected Object instantiate(Class<?> type, String where) {
        Object cached = instances.get(type);
        if (cached != null) return cached;
        for (JjqJsonbComponentCreator creator : ComponentCreators.LIST) {
            Object created = creator.getOrCreateComponent(type);
            if (created != null) {
                Object previous = instances.putIfAbsent(type, created);
                return previous != null ? previous : created;
            }
        }
        Object created = super.instantiate(type, where);
        instances.putIfAbsent(type, created);
        return created;
    }

    /**
     * Create a bridge from a JSON-B configuration.
     *
     * @param config   JSON-B configuration, or null for defaults
     * @param provider JSON-P provider override, or null for ServiceLoader lookup
     */
    public JjqJsonbBridge(JsonbConfig config, JsonProvider provider) {
        this.configuredProvider = provider;
        this.properties = config != null
                ? new LinkedHashMap<>(config.getAsMap()) : Map.of();
        this.namingStrategy = parseNamingStrategy(properties.get(JsonbConfig.PROPERTY_NAMING_STRATEGY));
        Object order = properties.get(JsonbConfig.PROPERTY_ORDER_STRATEGY);
        this.orderStrategy = order instanceof String s ? s
                : order instanceof PropertyOrderStrategy ? PropertyOrderStrategy.LEXICOGRAPHICAL
                : PropertyOrderStrategy.LEXICOGRAPHICAL;
        Object vis = properties.get(JsonbConfig.PROPERTY_VISIBILITY_STRATEGY);
        this.configuredVisibility = vis instanceof PropertyVisibilityStrategy strategy ? strategy : null;
        Object df = properties.get(JsonbConfig.DATE_FORMAT);
        this.configuredDateFormat = df instanceof String s ? s : null;
        Object loc = properties.get(JsonbConfig.LOCALE);
        this.configuredLocale = loc instanceof Locale l ? l : Locale.getDefault();
        this.strictIJSON = Boolean.TRUE.equals(properties.get(JsonbConfig.STRICT_IJSON));
        this.creatorParametersRequired = Boolean.TRUE.equals(
                properties.get(JsonbConfig.CREATOR_PARAMETERS_REQUIRED));
        Object bin = properties.get(JsonbConfig.BINARY_DATA_STRATEGY);
        this.binaryStrategy = strictIJSON ? BinaryDataStrategy.BASE_64_URL
                : (bin instanceof String s ? s : BinaryDataStrategy.BYTE);
        collectAdapters(properties.get(JsonbConfig.ADAPTERS));
        collectSerializers(properties.get(JsonbConfig.SERIALIZERS));
        collectDeserializers(properties.get("jsonb.derializers"));
        // Defensive: some API builds may expose the correctly-spelled key.
        if (configDeserializers.isEmpty()) collectDeserializers(properties.get(JsonbConfig.DESERIALIZERS));
    }


    private static Type genericArgument(Class<?> impl, Class<?> targetInterface) {
        return findGenericArgument(impl, targetInterface, new HashMap<>());
    }

    private static Type findGenericArgument(Type current, Class<?> targetInterface,
            Map<TypeVariable<?>, Type> env) {
        Class<?> raw = rawClass(current);
        if (raw == null) return null;
        if (current instanceof ParameterizedType pt) {
            TypeVariable<?>[] vars = raw.getTypeParameters();
            Type[] args = pt.getActualTypeArguments();
            for (int i = 0; i < vars.length && i < args.length; i++) {
                env.put(vars[i], substituteType(args[i], env));
            }
        }
        if (raw == targetInterface) {
            if (current instanceof ParameterizedType pt
                    && pt.getActualTypeArguments().length == 1) {
                return pt.getActualTypeArguments()[0];
            }
            return current;
        }
        for (Type iface : raw.getGenericInterfaces()) {
            Type resolved = substituteType(iface, env);
            Type found = findGenericArgument(resolved, targetInterface, new HashMap<>(env));
            if (found != null) return found;
        }
        Type superclass = raw.getGenericSuperclass();
        if (superclass != null) {
            return findGenericArgument(substituteType(superclass, env), targetInterface,
                    new HashMap<>(env));
        }
        return null;
    }

    private static Type substituteType(Type type, Map<TypeVariable<?>, Type> env) {
        if (type instanceof TypeVariable<?> variable) {
            Type bound = env.get(variable);
            return bound != null ? bound : variable;
        }
        if (type instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            Type[] mapped = new Type[args.length];
            boolean changed = false;
            for (int i = 0; i < args.length; i++) {
                mapped[i] = substituteType(args[i], env);
                changed |= mapped[i] != args[i];
            }
            if (!changed) return pt;
            Type raw = pt.getRawType();
            if (raw instanceof Class<?> c) {
                return new SimpleParameterizedType(c, mapped);
            }
            return pt;
        }
        return type;
    }

    private static final class SimpleParameterizedType implements ParameterizedType {
        private final Class<?> raw;
        private final Type[] args;
        SimpleParameterizedType(Class<?> raw, Type[] args) { this.raw = raw; this.args = args; }
        @Override public Type[] getActualTypeArguments() { return args.clone(); }
        @Override public Type getRawType() { return raw; }
        @Override public Type getOwnerType() { return null; }
    }

    private void collectAdapters(Object value) {
        if (value instanceof Object[] arr) {
            for (Object o : arr) {
                if (!(o instanceof JsonbAdapter<?, ?> adapter)) continue;
                Class<?> original = adapterOriginalClass(adapter.getClass());
                if (original != null) configAdapters.putIfAbsent(original, adapter);
            }
        }
    }

    private void collectSerializers(Object value) {
        if (value instanceof Object[] arr) {
            for (Object o : arr) {
                if (!(o instanceof JsonbSerializer<?> serializer)) continue;
                Type handled = genericArgument(serializer.getClass(), JsonbSerializer.class);
                Class<?> raw = rawClass(handled);
                if (raw != null) configSerializers.putIfAbsent(raw, serializer);
            }
        }
    }

    private void collectDeserializers(Object value) {
        if (value instanceof Object[] arr) {
            for (Object o : arr) {
                if (!(o instanceof JsonbDeserializer<?> deserializer)) continue;
                Type handled = genericArgument(deserializer.getClass(), JsonbDeserializer.class);
                Class<?> raw = rawClass(handled);
                if (raw != null) configDeserializers.putIfAbsent(raw, deserializer);
            }
        }
    }

    private static Class<?> adapterOriginalClass(Class<?> adapterClass) {
        Type[] args = resolveAdapterTypeArguments(adapterClass);
        return args == null ? null : rawClass(args[0]);
    }

    private static PropertyNamingStrategy parseNamingStrategy(Object value) {
        if (value instanceof PropertyNamingStrategy strategy) return strategy;
        if (!(value instanceof String s)) return null;
        return switch (s) {
            case PropertyNamingStrategy.LOWER_CASE_WITH_DASHES ->
                    JqNamingAdapter.KEBAB_CASE;
            case PropertyNamingStrategy.LOWER_CASE_WITH_UNDERSCORES ->
                    JqNamingAdapter.SNAKE_CASE;
            case PropertyNamingStrategy.UPPER_CAMEL_CASE ->
                    JqNamingAdapter.UPPER_CAMEL_CASE;
            case PropertyNamingStrategy.UPPER_CAMEL_CASE_WITH_SPACES ->
                    JqNamingAdapter.UPPER_CAMEL_CASE_WITH_SPACES;
            case PropertyNamingStrategy.CASE_INSENSITIVE -> null;
            default -> null;
        };
    }

    boolean isCaseInsensitiveNaming() {
        Object v = properties.get(JsonbConfig.PROPERTY_NAMING_STRATEGY);
        return PropertyNamingStrategy.CASE_INSENSITIVE.equals(v);
    }

    private JsonProvider provider() {
        if (configuredProvider != null) return configuredProvider;
        return JsonProvider.provider();
    }

    // ---- annotation / naming / visibility overrides ----

    private enum Direction { SERIALIZE, DESERIALIZE }

    @Override
    public boolean convertsBuiltinTypes() {
        return true;
    }

    @Override
    public boolean requireAllCreatorParameters() {
        return creatorParametersRequired;
    }

    @Override
    public boolean rejectDuplicatePropertyNames() {
        return true;
    }

    @Override
    public boolean discoverAccessorProperties() {
        return true;
    }

    @Override
    public boolean supportsTypeInfoChain() {
        return true;
    }

    @Override
    public boolean detectCircularReferences() {
        return true;
    }

    @Override
    public boolean bindInDocumentOrder(Class<?> type) {
        return true;
    }

    @Override
    public boolean requirePublicConstruction(Class<?> type) {
        return true;
    }

    @Override
    public boolean isIgnored(AnnotatedElement element) {
        validateTransientConflict(element);
        return super.isIgnored(element);
    }

    @Override
    public String resolveFieldName(AnnotatedElement element) {
        return wireName(element, Direction.SERIALIZE);
    }

    @Override
    public List<String> resolveAliases(AnnotatedElement element) {
        String ser = wireName(element, Direction.SERIALIZE);
        String deser = wireName(element, Direction.DESERIALIZE);
        if (ser != null && deser != null && !ser.equals(deser)) return List.of(deser);
        return List.of();
    }

    private String wireName(AnnotatedElement element, Direction direction) {
        String base = propertyName(element);
        if (base == null) return null;
        String explicit = explicitPropertyName(element, direction);
        if (explicit != null) return explicit;
        String transformed = transformName(base);
        return transformed != null ? transformed : base;
    }

    private static String propertyName(AnnotatedElement element) {
        if (element instanceof MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                String n = propertyName(raw);
                if (n != null) return n;
            }
            return null;
        }
        if (element instanceof Field f) return f.getName();
        if (element instanceof RecordComponent rc) return rc.getName();
        if (element instanceof Parameter p) return p.getName();
        if (element instanceof Method m) {
            String n = m.getName();
            if (m.getParameterCount() == 0 && n.startsWith("get") && n.length() > 3) {
                return decapitalize(n.substring(3));
            }
            if (m.getParameterCount() == 0 && n.startsWith("is") && n.length() > 2) {
                return decapitalize(n.substring(2));
            }
            if (m.getParameterCount() == 1 && n.startsWith("set") && n.length() > 3) {
                return decapitalize(n.substring(3));
            }
        }
        if (element instanceof Class<?> c) {
            JsonbPropertyOrder order = c.getAnnotation(JsonbPropertyOrder.class);
            return order == null ? null : c.getSimpleName();
        }
        return null;
    }

    private static String decapitalize(String name) {
        if (name.isEmpty()) return name;
        if (name.length() > 1 && Character.isUpperCase(name.charAt(0))
                && Character.isUpperCase(name.charAt(1))) return name;
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private String explicitPropertyName(AnnotatedElement element, Direction direction) {
        if (element instanceof Parameter p) {
            JsonbProperty prop = p.getAnnotation(JsonbProperty.class);
            return prop != null && !prop.value().isEmpty() ? prop.value() : null;
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate instanceof Method m) {
                if (direction == Direction.SERIALIZE && m.getParameterCount() != 0) continue;
                if (direction == Direction.DESERIALIZE && m.getParameterCount() != 1) continue;
            }
            JsonbProperty prop = candidate.getAnnotation(JsonbProperty.class);
            if (prop != null && !prop.value().isEmpty()) return prop.value();
        }
        return null;
    }

    private String transformName(String name) {
        if (namingStrategy == null) return name;
        String translated = namingStrategy.translateName(name);
        return translated != null ? translated : name;
    }

    private enum JqNamingAdapter implements PropertyNamingStrategy {
        KEBAB_CASE {
            @Override public String translateName(String s) {
                return io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.KEBAB_CASE.transform(s);
            }
        },
        SNAKE_CASE {
            @Override public String translateName(String s) {
                return io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.SNAKE_CASE.transform(s);
            }
        },
        UPPER_CAMEL_CASE {
            @Override public String translateName(String s) {
                return io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.UPPER_CAMEL_CASE.transform(s);
            }
        },
        UPPER_CAMEL_CASE_WITH_SPACES {
            @Override public String translateName(String s) {
                if (s == null || s.isEmpty()) return s;
                StringBuilder sb = new StringBuilder(s.length() + 4);
                boolean upperNext = true;
                char prev = 0;
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c == '_' || c == '-' || c == '.' || c == ' ') {
                        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
                        upperNext = true;
                        continue;
                    }
                    if (upperNext) {
                        sb.append(Character.toUpperCase(c));
                        upperNext = false;
                    } else if (Character.isUpperCase(c) && !Character.isUpperCase(prev)) {
                        sb.append(' ').append(c);
                    } else {
                        sb.append(c);
                    }
                    prev = c;
                }
                return sb.toString();
            }
        }
    }

    private void validateTransientConflict(AnnotatedElement element) {
        boolean transientPresent = false;
        boolean customizationPresent = false;
        List<AnnotatedElement> candidates = selfThenAccessors(element);
        for (AnnotatedElement candidate : candidates) {
            if (candidate.isAnnotationPresent(JsonbTransient.class)) transientPresent = true;
            if (hasCustomizationAnnotation(candidate)) customizationPresent = true;
        }
        if (transientPresent && customizationPresent) {
            throw new JqMapperException("@JsonbTransient conflicts with another JSON-B "
                    + "customization annotation on " + describeElement(element));
        }
    }

    private static boolean hasCustomizationAnnotation(AnnotatedElement element) {
        return element.isAnnotationPresent(JsonbProperty.class)
                || element.isAnnotationPresent(JsonbDateFormat.class)
                || element.isAnnotationPresent(JsonbNumberFormat.class)
                || element.isAnnotationPresent(JsonbTypeAdapter.class)
                || element.isAnnotationPresent(JsonbTypeSerializer.class)
                || element.isAnnotationPresent(JsonbTypeDeserializer.class)
                || element.isAnnotationPresent(jakarta.json.bind.annotation.JsonbNillable.class);
    }

    private static String describeElement(AnnotatedElement element) {
        if (element instanceof Field f) return f.getDeclaringClass().getName() + "." + f.getName();
        if (element instanceof Method m) return m.getDeclaringClass().getName() + "." + m.getName();
        if (element instanceof Parameter p) return "parameter " + p.getName();
        return String.valueOf(element);
    }

    @Override
    public Boolean resolveFieldVisibility(Class<?> mappedType, AnnotatedElement element) {
        PropertyVisibilityStrategy strategy = effectiveVisibilityStrategy(mappedType);
        Field field = fieldOf(element);
        if (strategy != null) {
            return field == null ? null : strategy.isVisible(field);
        }
        if (field == null) return null;
        if (field.getDeclaringClass().isRecord()) return false;
        boolean isPublic = Modifier.isPublic(field.getModifiers());
        boolean hasAccessors = hasAnyAccessor(mappedType, field.getName());
        return isPublic && !hasAccessors;
    }

    @Override
    public Boolean resolveMethodVisibility(Class<?> mappedType, AnnotatedElement element) {
        PropertyVisibilityStrategy strategy = effectiveVisibilityStrategy(mappedType);
        Method method = methodOf(element);
        if (strategy != null) {
            return method == null ? null : strategy.isVisible(method);
        }
        if (method == null) return null;
        return Modifier.isPublic(method.getModifiers());
    }

    @Override
    public boolean hasVisibilityStrategy(Class<?> type) {
        return true;
    }

    private PropertyVisibilityStrategy effectiveVisibilityStrategy(Class<?> type) {
        JsonbVisibility visibility = findVisibility(type);
        if (visibility != null) {
            return (PropertyVisibilityStrategy) instantiate(visibility.value(),
                    "@JsonbVisibility on " + type.getName());
        }
        return configuredVisibility;
    }

    private static JsonbVisibility findVisibility(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JsonbVisibility visibility = level.getAnnotation(JsonbVisibility.class);
            if (visibility != null) return visibility;
        }
        for (Class<?> iface : allInterfaces(type)) {
            JsonbVisibility visibility = iface.getAnnotation(JsonbVisibility.class);
            if (visibility != null) return visibility;
        }
        // Package-level visibility applies to subclasses/anonymous subclasses
        // declared in other packages too (the mapped superclass's package).
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            Package pkg = level.getPackage();
            if (pkg != null) {
                JsonbVisibility visibility = pkg.getAnnotation(JsonbVisibility.class);
                if (visibility != null) return visibility;
            }
        }
        return null;
    }

    private static boolean hasAnyAccessor(Class<?> type, String fieldName) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        String getter = "get" + cap;
        String isGetter = "is" + cap;
        String setter = "set" + cap;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Method m : level.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge() || Modifier.isStatic(m.getModifiers())) continue;
                String n = m.getName();
                if ((n.equals(getter) || n.equals(isGetter)) && m.getParameterCount() == 0) return true;
                if (n.equals(setter) && m.getParameterCount() == 1) return true;
            }
        }
        return false;
    }

    // ---- ordering ----

    @Override
    public JqOrder.Spec resolveOrder(Class<?> type) {
        JsonbPropertyOrder order = null;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            order = level.getAnnotation(JsonbPropertyOrder.class);
            if (order != null) break;
        }
        if (order == null || order.value().length == 0) return null;
        List<String> explicit = new ArrayList<>();
        for (String javaName : order.value()) {
            if (javaName == null || javaName.isEmpty()) continue;
            explicit.add(wireNameForJavaProperty(type, javaName));
        }
        return new JqOrder.Spec(explicit, false);
    }

    private String wireNameForJavaProperty(Class<?> type, String javaName) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            try {
                Field f = level.getDeclaredField(javaName);
                String explicit = f.getAnnotation(JsonbProperty.class) != null
                        ? f.getAnnotation(JsonbProperty.class).value() : null;
                if (explicit != null && !explicit.isEmpty()) return explicit;
                // accessor rename wins for serialization on field-backed properties
                String acc = accessorRename(type, javaName, Direction.SERIALIZE);
                if (acc != null) return acc;
                return transformName(javaName);
            } catch (NoSuchFieldException ignored) {
                // try next
            }
        }
        String acc = accessorRename(type, javaName, Direction.SERIALIZE);
        return acc != null ? acc : transformName(javaName);
    }

    private static String accessorRename(Class<?> type, String propName, Direction direction) {
        String cap = Character.toUpperCase(propName.charAt(0)) + propName.substring(1);
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Method m : level.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge() || Modifier.isStatic(m.getModifiers())) continue;
                boolean match = (direction == Direction.SERIALIZE
                        ? (m.getParameterCount() == 0 && (m.getName().equals("get" + cap)
                                || m.getName().equals("is" + cap)))
                        : (m.getParameterCount() == 1 && m.getName().equals("set" + cap)));
                if (!match) continue;
                JsonbProperty pp = m.getAnnotation(JsonbProperty.class);
                if (pp != null && !pp.value().isEmpty()) return pp.value();
            }
        }
        return null;
    }

    @Override
    public java.util.Comparator<PropertyOrderKey> propertyOrder(Class<?> type) {
        if (PropertyOrderStrategy.ANY.equals(orderStrategy)) return null;
        boolean reverse = PropertyOrderStrategy.REVERSE.equals(orderStrategy);
        if (reverse) {
            return (a, b) -> b.jsonName().compareTo(a.jsonName());
        }
        // Lexicographical default: superclass declarations first, each
        // class's properties sorted by final wire name.
        return (a, b) -> {
            int depthCmp = Integer.compare(b.declaringDepth(), a.declaringDepth());
            if (depthCmp != 0) return depthCmp;
            int nameCmp = a.jsonName().compareTo(b.jsonName());
            if (nameCmp != 0) return nameCmp;
            return a.javaName().compareTo(b.javaName());
        };
    }

    // ---- creator resolution ----

    @Override
    public Executable resolveJsonCreator(Class<?> type) {
        List<Executable> creators = new ArrayList<>();
        for (Method m : type.getDeclaredMethods()) {
            if (m.isAnnotationPresent(JsonbCreator.class)) creators.add(m);
        }
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (c.isAnnotationPresent(JsonbCreator.class)) creators.add(c);
        }
        if (creators.size() > 1) {
            throw new JqMapperException("@JsonbCreator on " + type.getName()
                    + ": at most one creator is allowed");
        }
        if (creators.isEmpty()) return null;
        Executable e = creators.get(0);
        if (e instanceof Method m && !Modifier.isStatic(m.getModifiers())) {
            throw new JqMapperException("@JsonbCreator on " + type.getName()
                    + ": factory method must be static: " + m.getName());
        }
        return e;
    }

    // ---- format handling ----

    @Override
    public JqFormat.Spec resolveFormat(AnnotatedElement element) {
        Class<?> type = elementType(element);
        if (type != null && (Date.class.isAssignableFrom(type)
                || Calendar.class.isAssignableFrom(type)
                || TimeZone.class.isAssignableFrom(type))) {
            return null; // handled by our converter
        }
        return super.resolveFormat(element);
    }

    @Override
    public ValueConverter<?> resolveConverter(AnnotatedElement element) {
        validateTransientConflict(element);
        ValueConverter<?> adapter = super.resolveConverter(element);
        if (adapter != null) return adapter;

        Class<?> type = elementType(element);
        // @JsonbTypeSerializer / @JsonbTypeDeserializer on members/parameters
        JsonbTypeSerializer serAnn = findMemberAnnotation(element, JsonbTypeSerializer.class);
        JsonbTypeDeserializer deserAnn = findMemberAnnotation(element, JsonbTypeDeserializer.class);
        if (serAnn != null || deserAnn != null) {
            Class<? extends JsonbSerializer> serClass = serAnn != null ? serAnn.value() : null;
            Class<? extends JsonbDeserializer> deserClass = deserAnn != null ? deserAnn.value() : null;
            return compositeSerializerConverter(serClass, deserClass, type,
                    "@JsonbTypeSerializer on " + describeElement(element));
        }

        if (type != null && isJsonbDateType(type)) {
            return new DateValueConverter(type, element, this);
        }

        if (type != null && isJsonbNumericType(type)) {
            NumberFormatSpec serSpec = effectiveNumberFormat(element, Direction.SERIALIZE);
            NumberFormatSpec deserSpec = effectiveNumberFormat(element, Direction.DESERIALIZE);
            if (serSpec != null || deserSpec != null) {
                NumberFormatConverter serConv = serSpec != null
                        ? new NumberFormatConverter(type, serSpec.pattern(), serSpec.locale()) : null;
                NumberFormatConverter deserConv = deserSpec != null
                        ? new NumberFormatConverter(type, deserSpec.pattern(), deserSpec.locale()) : null;
                return new DirectionalNumberFormatConverter(serConv, deserConv);
            }
        }
        return null;
    }

    private static <A extends Annotation> A findMemberAnnotation(AnnotatedElement element, Class<A> type) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            A ann = candidate.getAnnotation(type);
            if (ann != null) return ann;
        }
        return null;
    }

    private static boolean isJsonbDateType(Class<?> type) {
        return Date.class.isAssignableFrom(type) || Calendar.class.isAssignableFrom(type);
    }

    private static boolean isJsonbNumericType(Class<?> type) {
        return type == byte.class || type == Byte.class
                || type == short.class || type == Short.class
                || type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == float.class || type == Float.class
                || type == double.class || type == Double.class
                || type == BigInteger.class || type == BigDecimal.class;
    }

    private NumberFormatSpec effectiveNumberFormat(AnnotatedElement element, Direction direction) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate instanceof Method m) {
                if (direction == Direction.SERIALIZE && m.getParameterCount() != 0) continue;
                if (direction == Direction.DESERIALIZE && m.getParameterCount() != 1) continue;
            }
            JsonbNumberFormat fmt = candidate.getAnnotation(JsonbNumberFormat.class);
            if (fmt != null) return parseNumberFormat(fmt);
        }
        Class<?> declaring = getDeclaringClass(element);
        if (declaring == null) return null;
        for (Class<?> level = declaring; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JsonbNumberFormat fmt = level.getAnnotation(JsonbNumberFormat.class);
            if (fmt != null) return parseNumberFormat(fmt);
        }
        Package pkg = declaring.getPackage();
        if (pkg != null) {
            JsonbNumberFormat fmt = pkg.getAnnotation(JsonbNumberFormat.class);
            if (fmt != null) return parseNumberFormat(fmt);
        }
        return null;
    }

    private static NumberFormatSpec parseNumberFormat(JsonbNumberFormat fmt) {
        String pattern = fmt.value();
        if (pattern == null || pattern.equals("##default")) pattern = "";
        String locale = fmt.locale();
        if (locale == null || locale.equals("##default")) locale = "";
        return new NumberFormatSpec(pattern, locale);
    }

    private static final class DirectionalNumberFormatConverter implements ValueConverter<Object> {
        private final NumberFormatConverter ser;
        private final NumberFormatConverter deser;

        DirectionalNumberFormatConverter(NumberFormatConverter ser, NumberFormatConverter deser) {
            this.ser = ser;
            this.deser = deser;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            return fromJqValue(value, null);
        }

        @Override
        public Object fromJqValue(JqValue value, JqMapper mapper) {
            if (deser == null) throw new JqMapperException("No deserialization number format configured");
            return deser.fromJqValue(value);
        }

        @Override
        public JqValue toJqValue(Object value) {
            return toJqValue(value, null);
        }

        @Override
        public JqValue toJqValue(Object value, JqMapper mapper) {
            if (ser == null) throw new JqMapperException("No serialization number format configured");
            return ser.toJqValue(value);
        }
    }

    // ---- type converters ----

    private interface ConverterFactory {
        ValueConverter<?> create(Class<?> type);
    }

    @Override
    public ValueConverter<?> resolveTypeConverter(Class<?> type) {
        Object cached = converterCache.get(type);
        if (cached != null) {
            return cached == NO_CONVERTER ? null : (ValueConverter<?>) cached;
        }
        ValueConverter<?> created = createTypeConverter(type);
        if (created == null) converterCache.put(type, NO_CONVERTER);
        else converterCache.put(type, created);
        return created;
    }

    private ValueConverter<?> createTypeConverter(Class<?> type) {
        // 1. Programmatic config adapters (exact or assignable base type).
        ValueConverter<?> adapter = configAdapterFor(type);
        if (adapter != null) return adapter;

        // 2. Programmatic config serializers / deserializers.
        ValueConverter<?> serializer = configSerializerFor(type);
        if (serializer != null) return serializer;

        // 3. Annotation type/package adapter.
        ValueConverter<?> annotated = super.resolveTypeConverter(type);
        if (annotated != null) return annotated;

        // 4. Annotation class/package serializer/deserializer.
        JsonbTypeSerializer serTypeAnn = findTypeAnnotation(type, JsonbTypeSerializer.class);
        JsonbTypeDeserializer deserTypeAnn = findTypeAnnotation(type, JsonbTypeDeserializer.class);
        Class<? extends JsonbSerializer> serClass = serTypeAnn != null ? serTypeAnn.value() : null;
        Class<? extends JsonbDeserializer> deserClass = deserTypeAnn != null ? deserTypeAnn.value() : null;
        if (serClass != null || deserClass != null) {
            return compositeSerializerConverter(serClass, deserClass, type,
                    "type serializer/deserializer on " + type.getName());
        }

        // 5. JSON-B built-in conversions.
        if (Date.class.isAssignableFrom(type) || Calendar.class.isAssignableFrom(type)) {
            return new DateValueConverter(type, null, this);
        }
        if (TimeZone.class.isAssignableFrom(type)) {
            return new TimeZoneConverter(type == SimpleTimeZone.class);
        }
        if (type == byte[].class) {
            return new BinaryConverter(binaryStrategy);
        }
        if (JsonValue.class.isAssignableFrom(type)) {
            return new JsonpConverter(type, this);
        }
        if (type == float.class || type == Float.class
                || type == double.class || type == Double.class
                || type == BigDecimal.class) {
            return new FloatingConverter(type);
        }
        if (type == OptionalDouble.class) {
            return new OptionalDoubleConverter();
        }
        if (type == Number.class) {
            return new AbstractNumberConverter();
        }
        if (type == Object.class) {
            return new UntypedObjectConverter();
        }
        if (strictIJSON && isJavaTimeTemporal(type)) {
            return new StrictTemporalConverter(type);
        }
        if (type == Duration.class && strictIJSON) {
            return new StrictDurationConverter();
        }
        return null;
    }

    private static <A extends Annotation> A findTypeAnnotation(Class<?> type, Class<A> annotation) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            A ann = level.getAnnotation(annotation);
            if (ann != null) return ann;
        }
        for (Class<?> iface : allInterfaces(type)) {
            A ann = iface.getAnnotation(annotation);
            if (ann != null) return ann;
        }
        Package pkg = type.getPackage();
        return pkg == null ? null : pkg.getAnnotation(annotation);
    }

    private static boolean isJavaTimeTemporal(Class<?> type) {
        return type == Instant.class || type == LocalDate.class || type == LocalDateTime.class
                || type == LocalTime.class || type == OffsetDateTime.class
                || type == ZonedDateTime.class;
    }

    private ValueConverter<?> configAdapterFor(Class<?> type) {
        for (Map.Entry<Class<?>, JsonbAdapter<?, ?>> entry : configAdapters.entrySet()) {
            Class<?> original = entry.getKey();
            if (original == type || (!original.isInterface() && original.isAssignableFrom(type))) {
                ValueConverter<?> conv = adapterConverters.get(entry.getKey());
                if (conv == null) {
                    conv = createAdapterConverter(entry.getValue(), entry.getValue().getClass(),
                            original, "JsonbConfig adapter " + entry.getValue().getClass().getName(), true);
                    adapterConverters.put(entry.getKey(), conv);
                }
                return conv;
            }
        }
        // An adapter for an interface should still match implementing classes.
        for (Map.Entry<Class<?>, JsonbAdapter<?, ?>> entry : configAdapters.entrySet()) {
            if (entry.getKey().isAssignableFrom(type)) {
                ValueConverter<?> conv = adapterConverters.get(entry.getKey());
                if (conv == null) {
                    conv = createAdapterConverter(entry.getValue(), entry.getValue().getClass(),
                            entry.getKey(), "JsonbConfig adapter " + entry.getValue().getClass().getName(), true);
                    adapterConverters.put(entry.getKey(), conv);
                }
                return conv;
            }
        }
        return null;
    }

    private ValueConverter<?> configSerializerFor(Class<?> type) {
        Class<?> serKey = null;
        JsonbSerializer<?> serializer = null;
        Class<?> deserKey = null;
        JsonbDeserializer<?> deserializer = null;
        for (Map.Entry<Class<?>, JsonbSerializer<?>> entry : configSerializers.entrySet()) {
            if (entry.getKey() == type || entry.getKey().isAssignableFrom(type)) {
                if (serKey == null || serKey.isAssignableFrom(entry.getKey())) {
                    serKey = entry.getKey();
                    serializer = entry.getValue();
                }
            }
        }
        for (Map.Entry<Class<?>, JsonbDeserializer<?>> entry : configDeserializers.entrySet()) {
            if (entry.getKey() == type || entry.getKey().isAssignableFrom(type)) {
                if (deserKey == null || deserKey.isAssignableFrom(entry.getKey())) {
                    deserKey = entry.getKey();
                    deserializer = entry.getValue();
                }
            }
        }
        if (serializer == null && deserializer == null) return null;
        Class<?> key = serKey != null ? serKey : deserKey;
        return serializerConverter(serializer, deserializer, key,
                "JsonbConfig serializer/deserializer for " + key.getName());
    }

    private ValueConverter<?> compositeSerializerConverter(
            Class<? extends JsonbSerializer> serClass,
            Class<? extends JsonbDeserializer> deserClass,
            Class<?> handledType, String where) {
        JsonbSerializer<?> serializer = serClass == null ? null
                : (JsonbSerializer<?>) instantiate((Class<?>) serClass, where);
        JsonbDeserializer<?> deserializer = deserClass == null ? null
                : (JsonbDeserializer<?>) instantiate((Class<?>) deserClass, where);
        return serializerConverter(serializer, deserializer, handledType, where);
    }

    private ValueConverter<?> serializerConverter(JsonbSerializer<?> serializer,
            JsonbDeserializer<?> deserializer, Type handledType, String where) {
        return new ValueConverter<Object>() {
            @Override
            public Object fromJqValue(JqValue value) {
                return fromJqValue(value, null);
            }

            @Override
            public Object fromJqValue(JqValue value, JqMapper mapper) {
                if (deserializer == null) {
                    if (value == null || value instanceof JqNull) return null;
                    if (handledType != null && mapper != null) {
                        return mapper.fromJqValue(value, handledType);
                    }
                    throw new JqMapperException(where + ": no JsonbDeserializer configured");
                }
                JsonProvider provider = provider();
                TreeJsonParser parser = new TreeJsonParser(value, provider);
                DeserializationContext ctx = deserializationContext(mapper, provider);
                try {
                    return ((JsonbDeserializer<Object>) deserializer).deserialize(parser, ctx, handledType);
                } catch (JsonbException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new JqMapperException(where + ": deserializer failed (" + e.getMessage() + ")", e);
                }
            }

            @Override
            public JqValue toJqValue(Object value) {
                return toJqValue(value, null);
            }

            @Override
            public JqValue toJqValue(Object value, JqMapper mapper) {
                if (serializer == null) {
                    if (value == null) return JqNull.NULL;
                    return TypeConverter.toJqValue(value, mapper);
                }
                TreeJsonGenerator generator = new TreeJsonGenerator();
                SerializationContext ctx = serializationContext(mapper);
                try {
                    ((JsonbSerializer<Object>) serializer).serialize(value, generator, ctx);
                } catch (JsonbException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new JqMapperException(where + ": serializer failed (" + e.getMessage() + ")", e);
                }
                return generator.toJqValue();
            }
        };
    }

    private SerializationContext serializationContext(JqMapper mapper) {
        return new SerializationContext() {
            @Override
            public <T> void serialize(String key, T object, JsonGenerator generator) {
                if (!(generator instanceof TreeJsonGenerator tree)) {
                    throw new JqMapperException("Unsupported JsonGenerator implementation: " + generator);
                }
                tree.writeJqValue(key, mapper.toJqValue(object));
            }

            @Override
            public <T> void serialize(T object, JsonGenerator generator) {
                if (!(generator instanceof TreeJsonGenerator tree)) {
                    throw new JqMapperException("Unsupported JsonGenerator implementation: " + generator);
                }
                tree.writeJqValue(mapper.toJqValue(object));
            }
        };
    }

    private DeserializationContext deserializationContext(JqMapper mapper, JsonProvider provider) {
        return new DeserializationContext() {
            @Override
            public <T> T deserialize(Class<T> type, JsonParser parser) {
                return deserialize((Type) type, parser);
            }

            @Override
            public <T> T deserialize(Type type, JsonParser parser) {
                if (!(parser instanceof TreeJsonParser tp)) {
                    throw new JqMapperException("Unsupported JsonParser implementation: " + parser);
                }
                JsonParser.Event current = tp.peekCurrent();
                if (current == null || current == JsonParser.Event.KEY_NAME) {
                    if (!tp.hasNext()) {
                        throw new JqMapperException("Unexpected end of JSON while deserializing " + type);
                    }
                    current = tp.next();
                }
                if (current == JsonParser.Event.START_OBJECT
                        || current == JsonParser.Event.START_ARRAY) {
                    JqValue node = tp.currentNode();
                    int end = tp.currentMatchingEnd();
                    T result = mapper.fromJqValue(node, type);
                    tp.jumpTo(end);
                    return result;
                }
                JqValue node = tp.currentNode();
                return mapper.fromJqValue(node, type);
            }
        };
    }

    // ---- date/time conversion ----

    private record DateFormatSpec(String pattern, Locale locale, boolean timeInMillis) {}

    private DateFormatSpec effectiveDateFormat(AnnotatedElement element, Direction direction, Class<?> targetType) {
        if (element != null) {
            for (AnnotatedElement candidate : selfThenAccessors(element)) {
                if (candidate instanceof Method m) {
                    if (direction == Direction.SERIALIZE && m.getParameterCount() != 0) continue;
                    if (direction == Direction.DESERIALIZE && m.getParameterCount() != 1) continue;
                }
                JsonbDateFormat fmt = candidate.getAnnotation(JsonbDateFormat.class);
                if (fmt != null) return parseDateFormat(fmt);
            }
            Class<?> declaring = getDeclaringClass(element);
            if (declaring != null) {
                for (Class<?> level = declaring; level != null && level != Object.class;
                        level = level.getSuperclass()) {
                    JsonbDateFormat fmt = level.getAnnotation(JsonbDateFormat.class);
                    if (fmt != null) return parseDateFormat(fmt);
                }
                Package pkg = declaring.getPackage();
                if (pkg != null) {
                    JsonbDateFormat fmt = pkg.getAnnotation(JsonbDateFormat.class);
                    if (fmt != null) return parseDateFormat(fmt);
                }
            }
        }
        if (configuredDateFormat != null) {
            return new DateFormatSpec(configuredDateFormat, configuredLocale, false);
        }
        return new DateFormatSpec(null, configuredLocale, false);
    }

    private DateFormatSpec parseDateFormat(JsonbDateFormat fmt) {
        String value = fmt.value();
        if (value == null || value.isEmpty() || JsonbDateFormat.DEFAULT_FORMAT.equals(value)) {
            return new DateFormatSpec(null, localeOf(fmt.locale()), false);
        }
        if (JsonbDateFormat.TIME_IN_MILLIS.equals(value)) {
            return new DateFormatSpec(null, localeOf(fmt.locale()), true);
        }
        return new DateFormatSpec(value, localeOf(fmt.locale()), false);
    }

    private Locale localeOf(String tag) {
        if (tag == null || tag.isEmpty() || JsonbDateFormat.DEFAULT_LOCALE.equals(tag)) {
            return configuredLocale != null ? configuredLocale : Locale.getDefault();
        }
        String normalized = tag.replace('_', '-');
        return Locale.forLanguageTag(normalized);
    }

    private static final class DateValueConverter implements ValueConverter<Object> {
        private final Class<?> targetType;
        private final DateFormatSpec ser;
        private final DateFormatSpec deser;
        private final JjqJsonbBridge bridge;
        private final boolean strict;

        DateValueConverter(Class<?> targetType, AnnotatedElement element, JjqJsonbBridge bridge) {
            this.targetType = targetType;
            this.bridge = bridge;
            this.strict = bridge.strictIJSON;
            this.ser = bridge.effectiveDateFormat(element, Direction.SERIALIZE, targetType);
            this.deser = bridge.effectiveDateFormat(element, Direction.DESERIALIZE, targetType);
        }

        @Override
        public Object fromJqValue(JqValue value) {
            return fromJqValue(value, null);
        }

        @Override
        public Object fromJqValue(JqValue value, JqMapper mapper) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqNumber num) return buildDate(num.longValue(), ZoneOffset.UTC, false);
            if (!(value instanceof JqString s)) {
                throw new JqMapperException("Expected date/time string or number for "
                        + targetType.getName() + ", got " + value.type());
            }
            String text = s.stringValue().trim();
            if (deser.timeInMillis()) {
                try {
                    return buildDate(Long.parseLong(text), ZoneOffset.UTC, false);
                } catch (NumberFormatException e) {
                    throw new JqMapperException("Cannot parse '" + text + "' as epoch milliseconds", e);
                }
            }
            if (deser.pattern() != null) {
                DateTimeFormatter fmt = DateTimeFormatter.ofPattern(deser.pattern(), deser.locale());
                try {
                    ZonedDateTime zdt = ZonedDateTime.parse(text, fmt);
                    return buildDate(zdt.toInstant().toEpochMilli(), zdt.getZone(), true);
                } catch (DateTimeParseException ignored) {
                    try {
                        TemporalAccessor ta = fmt.parse(text);
                        LocalDateTime ldt = LocalDateTime.from(ta);
                        ZoneId zone = ta.query(TemporalQueries.zone());
                        if (zone == null) zone = ZoneId.of("UTC");
                        long millis = ldt.atZone(zone).toInstant().toEpochMilli();
                        return buildDate(millis, zone, true);
                    } catch (RuntimeException e) {
                        try {
                            LocalDate ld = LocalDate.parse(text, fmt);
                            return buildDate(ld.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
                                    ZoneOffset.UTC, false);
                        } catch (RuntimeException e2) {
                            throw new JqMapperException("Cannot parse '" + text + "' as date with pattern '"
                                    + deser.pattern() + "'", e2);
                        }
                    }
                }
            }
            return parseIsoDate(text);
        }

        private Object parseIsoDate(String text) {
            try {
                ZonedDateTime zdt = ZonedDateTime.parse(text);
                return buildDate(zdt.toInstant().toEpochMilli(), zdt.getZone(), true);
            } catch (DateTimeParseException ignored) {
                // try next
            }
            try {
                OffsetDateTime odt = OffsetDateTime.parse(text);
                return buildDate(odt.toInstant().toEpochMilli(), odt.getOffset(), true);
            } catch (DateTimeParseException ignored) {
                // try next
            }
            try {
                LocalDateTime ldt = LocalDateTime.parse(text);
                return buildDate(ldt.toInstant(ZoneOffset.UTC).toEpochMilli(), ZoneOffset.UTC, true);
            } catch (DateTimeParseException ignored) {
                // try next
            }
            try {
                LocalDate ld = LocalDate.parse(text);
                return buildDate(ld.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
                        ZoneOffset.UTC, false);
            } catch (DateTimeParseException ignored) {
                // try next
            }
            try {
                Instant instant = Instant.parse(text);
                return buildDate(instant.toEpochMilli(), ZoneOffset.UTC, true);
            } catch (DateTimeParseException e) {
                throw new JqMapperException("Cannot parse '" + text + "' as ISO date/time", e);
            }
        }

        private Object buildDate(long millis, ZoneId zone, boolean preserveZone) {
            if (targetType == Date.class) {
                return new Date(millis);
            }
            Calendar calendar = targetType == GregorianCalendar.class
                    ? new GregorianCalendar(TimeZone.getTimeZone(zone))
                    : Calendar.getInstance(TimeZone.getTimeZone(zone));
            calendar.clear();
            calendar.setTimeInMillis(millis);
            return calendar;
        }

        @Override
        public JqValue toJqValue(Object value) {
            return toJqValue(value, null);
        }

        @Override
        public JqValue toJqValue(Object value, JqMapper mapper) {
            if (value == null) return JqNull.NULL;
            long millis = value instanceof Date d ? d.getTime() : ((Calendar) value).getTimeInMillis();
            if (ser.timeInMillis()) return JqNumber.of(millis);
            if (ser.pattern() != null) {
                DateTimeFormatter fmt = DateTimeFormatter.ofPattern(ser.pattern(), ser.locale())
                        .withZone(ZoneId.of("UTC"));
                ZonedDateTime zdt = Instant.ofEpochMilli(millis).atZone(ZoneId.of("UTC"));
                return JqString.of(fmt.format(zdt));
            }
            if (strict) {
                return JqString.of(strictFormat(millis, value));
            }
            if (value instanceof Calendar calendar) {
                ZonedDateTime zdt = toZoned(calendar);
                DateTimeFormatter fmt = hasTimeFields(calendar)
                        ? DateTimeFormatter.ISO_DATE_TIME : DateTimeFormatter.ISO_DATE;
                return JqString.of(fmt.format(zdt));
            }
            ZonedDateTime zdt = Instant.ofEpochMilli(millis).atZone(ZoneId.of("UTC"));
            return JqString.of(DateTimeFormatter.ISO_DATE_TIME.format(zdt));
        }

        private String strictFormat(long millis, Object value) {
            ZonedDateTime zdt;
            if (value instanceof Calendar calendar) {
                zdt = toZoned(calendar);
            } else {
                zdt = Instant.ofEpochMilli(millis).atZone(ZoneId.of("UTC"));
            }
            return strictIjsonString(zdt.toLocalDateTime(), zdt.getOffset());
        }
    }

    private static ZonedDateTime toZoned(Calendar calendar) {
        if (calendar instanceof GregorianCalendar gc) return gc.toZonedDateTime();
        return Instant.ofEpochMilli(calendar.getTimeInMillis())
                .atZone(calendar.getTimeZone().toZoneId());
    }

    private static boolean hasTimeFields(Calendar calendar) {
        return calendar.isSet(Calendar.HOUR_OF_DAY) || calendar.isSet(Calendar.HOUR)
                || calendar.isSet(Calendar.AM_PM) || calendar.isSet(Calendar.MINUTE)
                || calendar.isSet(Calendar.SECOND) || calendar.isSet(Calendar.MILLISECOND);
    }

    private static String strictIjsonString(LocalDateTime ldt, ZoneOffset offset) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
        int totalMinutes = offset.getTotalSeconds() / 60;
        int hours = Math.abs(totalMinutes) / 60;
        int mins = Math.abs(totalMinutes) % 60;
        String sign = totalMinutes < 0 ? "-" : "+";
        return fmt.format(ldt) + "Z" + sign + String.format("%02d:%02d", hours, mins);
    }

    private static final class StrictTemporalConverter implements ValueConverter<Object> {
        private final Class<?> type;

        StrictTemporalConverter(Class<?> type) {
            this.type = type;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (!(value instanceof JqString s)) {
                throw new JqMapperException("Expected strict I-JSON date string for " + type.getName());
            }
            String text = s.stringValue();
            String local = text;
            int z = text.indexOf('Z');
            if (z >= 0) local = text.substring(0, z);
            try {
                LocalDateTime ldt = LocalDateTime.parse(local);
                if (type == LocalDateTime.class) return ldt;
                if (type == LocalDate.class) return ldt.toLocalDate();
                if (type == LocalTime.class) return ldt.toLocalTime();
                if (type == Instant.class) return ldt.toInstant(ZoneOffset.UTC);
                if (type == OffsetDateTime.class) return ldt.atOffset(ZoneOffset.UTC);
                if (type == ZonedDateTime.class) return ldt.atZone(ZoneOffset.UTC);
            } catch (RuntimeException ignored) {
                // fall through
            }
            if (type == Instant.class) return Instant.parse(text);
            throw new JqMapperException("Cannot parse strict I-JSON date: " + text);
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            if (value instanceof Instant i) {
                return JqString.of(strictIjsonString(LocalDateTime.ofInstant(i, ZoneOffset.UTC), ZoneOffset.UTC));
            }
            if (value instanceof LocalDate d) {
                return JqString.of(strictIjsonString(d.atStartOfDay(), ZoneOffset.UTC));
            }
            if (value instanceof LocalTime t) {
                return JqString.of(strictIjsonString(LocalDateTime.of(LocalDate.of(1970, 1, 1), t), ZoneOffset.UTC));
            }
            if (value instanceof LocalDateTime dt) {
                return JqString.of(strictIjsonString(dt, ZoneOffset.UTC));
            }
            if (value instanceof OffsetDateTime odt) {
                return JqString.of(strictIjsonString(odt.toLocalDateTime(), odt.getOffset()));
            }
            if (value instanceof ZonedDateTime zdt) {
                return JqString.of(strictIjsonString(zdt.toLocalDateTime(), zdt.getOffset()));
            }
            return JqString.of(value.toString());
        }
    }

    private static final class StrictDurationConverter implements ValueConverter<Object> {
        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqString s) return Duration.parse(s.stringValue());
            throw new JqMapperException("Expected duration string");
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            Duration d = (Duration) value;
            long total = d.getSeconds();
            boolean negative = total < 0;
            total = Math.abs(total);
            long hours = total / 3600;
            long minutes = (total % 3600) / 60;
            long seconds = total % 60;
            StringBuilder sb = new StringBuilder("PT");
            if (negative) sb.insert(0, '-');
            if (hours > 0) sb.append(hours).append('H');
            if (minutes > 0) sb.append(minutes).append('M');
            if (seconds > 0 || (hours == 0 && minutes == 0)) sb.append(seconds).append('S');
            return JqString.of(sb.toString());
        }
    }

    // ---- timezone conversion ----

    private static final class TimeZoneConverter implements ValueConverter<Object> {
        private final boolean simple;

        TimeZoneConverter(boolean simple) {
            this.simple = simple;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (!(value instanceof JqString s)) {
                throw new JqMapperException("Expected time zone string");
            }
            String id = s.stringValue();
            if (id.isEmpty() || isDeprecatedTimezoneId(id)) {
                throw new JqMapperException("Invalid or deprecated time zone ID: " + id);
            }
            if (simple) {
                Integer offset = parseGmtOffset(id);
                if (offset != null) return new SimpleTimeZone(offset, id);
                if (id.equals("UTC") || id.equals("GMT")) return new SimpleTimeZone(0, id);
                TimeZone tz = TimeZone.getTimeZone(id);
                if (!id.equals(tz.getID()) && !Arrays.asList(TimeZone.getAvailableIDs()).contains(id)) {
                    throw new JqMapperException("Unknown time zone ID: " + id);
                }
                return new SimpleTimeZone(tz.getRawOffset(), id);
            }
            if (id.equals("UTC")) return TimeZone.getTimeZone("UTC");
            if (id.equals("GMT")) return TimeZone.getTimeZone("GMT");
            if (parseGmtOffset(id) != null) return TimeZone.getTimeZone(id);
            if (!Arrays.asList(TimeZone.getAvailableIDs()).contains(id)) {
                throw new JqMapperException("Unknown time zone ID: " + id);
            }
            return TimeZone.getTimeZone(id);
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            return JqString.of(((TimeZone) value).getID());
        }
    }

    private static boolean isDeprecatedTimezoneId(String id) {
        if (id.length() != 3) return false;
        if (id.equals("UTC") || id.equals("GMT")) return false;
        return id.chars().allMatch(c -> c >= 'A' && c <= 'Z');
    }

    private static Integer parseGmtOffset(String id) {
        if (!id.startsWith("GMT") && !id.startsWith("UTC")) return null;
        String rest = id.substring(3);
        if (rest.isEmpty()) return 0;
        int sign;
        if (rest.startsWith("+")) sign = 1;
        else if (rest.startsWith("-")) sign = -1;
        else return null;
        rest = rest.substring(1);
        int hours;
        int minutes = 0;
        int colon = rest.indexOf(':');
        try {
            if (colon >= 0) {
                hours = Integer.parseInt(rest.substring(0, colon));
                minutes = Integer.parseInt(rest.substring(colon + 1));
            } else if (rest.length() == 4) {
                hours = Integer.parseInt(rest.substring(0, 2));
                minutes = Integer.parseInt(rest.substring(2, 4));
            } else if (rest.length() <= 2) {
                hours = Integer.parseInt(rest);
            } else {
                return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return sign * (hours * 3_600_000 + minutes * 60_000);
    }

    // ---- binary ----

    private static final class BinaryConverter implements ValueConverter<Object> {
        private final String strategy;

        BinaryConverter(String strategy) {
            this.strategy = strategy;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqString s) {
                String text = s.stringValue().replace("\r", "").replace("\n", "");
                try {
                    if (BinaryDataStrategy.BASE_64_URL.equals(strategy)) {
                        if (!text.contains("-") && !text.contains("_")) {
                            try { return Base64.getDecoder().decode(text); } catch (IllegalArgumentException ignored) { }
                        }
                        return Base64.getUrlDecoder().decode(text);
                    }
                    return Base64.getDecoder().decode(text);
                } catch (IllegalArgumentException e) {
                    throw new JqMapperException("Invalid Base64 binary data: " + e.getMessage(), e);
                }
            }
            if (value instanceof JqArray arr) {
                byte[] out = new byte[arr.size()];
                for (int i = 0; i < out.length; i++) {
                    JqValue v = arr.get(i);
                    if (!(v instanceof JqNumber n)) {
                        throw new JqMapperException("Binary byte array element " + i + " is not a number");
                    }
                    int b = n.intValue();
                    if (b < 0 || b > 255) {
                        throw new JqMapperException("Binary byte out of range at index " + i + ": " + b);
                    }
                    out[i] = (byte) b;
                }
                return out;
            }
            throw new JqMapperException("Expected binary data as string or byte array");
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            byte[] bytes = (byte[]) value;
            if (BinaryDataStrategy.BYTE.equals(strategy)) {
                JqValue[] out = new JqValue[bytes.length];
                for (int i = 0; i < bytes.length; i++) out[i] = JqNumber.of(bytes[i] & 0xFF);
                return JqArray.ofTrusted(out);
            }
            if (BinaryDataStrategy.BASE_64_URL.equals(strategy)) {
                return JqString.of(Base64.getUrlEncoder().encodeToString(bytes));
            }
            return JqString.of(Base64.getEncoder().encodeToString(bytes));
        }
    }

    // ---- JSON-P ----

    private static final class JsonpConverter implements ValueConverter<Object> {
        private final Class<?> targetType;
        private final JjqJsonbBridge bridge;

        JsonpConverter(Class<?> targetType, JjqJsonbBridge bridge) {
            this.targetType = targetType;
            this.bridge = bridge;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            return fromJqValue(value, null);
        }

        @Override
        public Object fromJqValue(JqValue value, JqMapper mapper) {
            if (value == null) return null;
            if (value instanceof JqNull) {
                return JsonValue.NULL;
            }
            JsonValue json = JsonpValues.toJsonValue(value, bridge.provider());
            if (targetType == JsonValue.class || targetType.isInstance(json)) {
                if (targetType == JsonObject.class) {
                    if (!(json instanceof JsonObject)) throw mismatchJsonp(json);
                } else if (targetType == JsonArray.class) {
                    if (!(json instanceof JsonArray)) throw mismatchJsonp(json);
                } else if (targetType == JsonStructure.class) {
                    if (!(json instanceof JsonStructure)) throw mismatchJsonp(json);
                } else if (targetType == JsonString.class) {
                    if (!(json instanceof JsonString)) throw mismatchJsonp(json);
                } else if (targetType == JsonNumber.class) {
                    if (!(json instanceof JsonNumber)) throw mismatchJsonp(json);
                }
                return json;
            }
            throw mismatchJsonp(json);
        }

        private JqMapperException mismatchJsonp(JsonValue json) {
            return new JqMapperException("Cannot convert JSON " + json.getValueType()
                    + " to " + targetType.getName());
        }

        @Override
        public JqValue toJqValue(Object value) {
            return toJqValue(value, null);
        }

        @Override
        public JqValue toJqValue(Object value, JqMapper mapper) {
            if (value == null) return JqNull.NULL;
            return JsonpValues.toJqValue((JsonValue) value);
        }
    }

    // ---- numeric conversions ----

    private static final class FloatingConverter implements ValueConverter<Object> {
        private final Class<?> type;

        FloatingConverter(Class<?> type) {
            this.type = type;
        }

        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) {
                if (type == float.class) return 0f;
                if (type == double.class) return 0d;
                return null;
            }
            BigDecimal decimal;
            if (value instanceof JqNumber n) {
                if (type == BigDecimal.class && n.isFloatLexed()) {
                    decimal = BigDecimal.valueOf(n.doubleValue());
                } else {
                    decimal = n.decimalValue();
                }
            } else if (value instanceof JqString s) {
                try { decimal = new BigDecimal(s.stringValue().trim()); }
                catch (NumberFormatException e) { throw new JqMapperException("Invalid number: " + s.stringValue(), e); }
            } else throw new JqMapperException("Expected number at " + value.type());
            if (type == float.class || type == Float.class) return decimal.floatValue();
            if (type == double.class || type == Double.class) return decimal.doubleValue();
            return decimal;
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            if (value instanceof BigDecimal bd) {
                return JqNumber.ofWire(bd, bd.toString());
            }
            if (value instanceof Float f) {
                if (!Float.isFinite(f)) return JqNull.NULL;
                String text = new BigDecimal(Float.toString(f)).toString();
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
            if (value instanceof Double d) {
                if (!Double.isFinite(d)) return JqNull.NULL;
                String text = Double.toString(d);
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
            return JqNumber.of((Number) value);
        }
    }

    private static final class OptionalDoubleConverter implements ValueConverter<Object> {
        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return OptionalDouble.empty();
            if (value instanceof JqNumber n) return OptionalDouble.of(n.doubleValue());
            if (value instanceof JqString s) {
                try { return OptionalDouble.of(Double.parseDouble(s.stringValue())); }
                catch (NumberFormatException e) { throw new JqMapperException("Invalid double: " + s.stringValue(), e); }
            }
            throw new JqMapperException("Expected number for OptionalDouble");
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (!(value instanceof OptionalDouble opt) || opt.isEmpty()) return JqNull.NULL;
            double d = opt.getAsDouble();
            if (!Double.isFinite(d)) return JqNull.NULL;
            String text = Double.toString(d);
            return JqNumber.ofWire(new BigDecimal(text), text);
        }
    }

    private static final class AbstractNumberConverter implements ValueConverter<Object> {
        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqNumber n) {
                if (n.isFloatLexed()) return BigDecimal.valueOf(n.doubleValue());
                return n.decimalValue();
            }
            if (value instanceof JqString s) {
                try { return new BigDecimal(s.stringValue().trim()); }
                catch (NumberFormatException e) { throw new JqMapperException("Invalid number: " + s.stringValue(), e); }
            }
            throw new JqMapperException("Expected number for Number");
        }

        @Override
        public JqValue toJqValue(Object value) {
            if (value == null) return JqNull.NULL;
            if (value instanceof BigDecimal bd) return JqNumber.ofWire(bd, bd.toString());
            if (value instanceof Float f && Float.isFinite(f)) {
                String text = Float.toString(f);
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
            if (value instanceof Double d && Double.isFinite(d)) {
                String text = Double.toString(d);
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
            return JqNumber.of((Number) value);
        }
    }

    private static final class UntypedObjectConverter implements ValueConverter<Object> {
        @Override
        public Object fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqBoolean b) return b.booleanValue();
            if (value instanceof JqString s) return s.stringValue();
            if (value instanceof JqNumber n) {
                if (n.isFloatLexed()) return BigDecimal.valueOf(n.doubleValue());
                return n.decimalValue();
            }
            if (value instanceof JqArray arr) {
                List<Object> list = new ArrayList<>(arr.size());
                for (JqValue element : arr) list.add(fromJqValue(element));
                return list;
            }
            if (value instanceof JqObject obj) {
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                for (int i = 0; i < obj.size(); i++) {
                    map.put(obj.keyAt(i), fromJqValue(obj.valueAt(i)));
                }
                return map;
            }
            return value.toJavaObject();
        }

        @Override
        public JqValue toJqValue(Object value) {
            return toJqValue(value, null);
        }

        @Override
        public JqValue toJqValue(Object value, JqMapper mapper) {
            if (value == null) return JqNull.NULL;
            if (value instanceof JqValue jv) return jv;
            if (value.getClass() == Object.class) return JqObject.EMPTY;
            return TypeConverter.toJqValue(value, mapper);
        }
    }
}
