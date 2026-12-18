package io.hyperfoil.tools.jjq.mapper.jackson;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.JsonView;
import io.hyperfoil.tools.jjq.mapper.JqFormat;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.JqOrder;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.Set;

/**
 * Bridges Jackson 2 annotations into jjq-mapper's annotation system.
 *
 * <p>Supports:</p>
 * <ul>
 *   <li>{@code @JsonProperty("name")} → field name override</li>
 *   <li>{@code @JsonIgnore} → field exclusion</li>
 *   <li>{@code @JsonIgnoreProperties({"a","b"})} → class-level field exclusion</li>
 *   <li>{@code @JsonInclude(NON_NULL)} → inclusion strategy</li>
 *   <li>{@code @JsonAnySetter} (method form) → unknown-key capture</li>
 *   <li>{@code @JsonAnyGetter} (method form) → extra-field emission</li>
 * </ul>
 *
 * <p>Register via ServiceLoader (automatic when on classpath) or explicitly:</p>
 * <pre>{@code
 * JqMapper mapper = JqMapper.builder()
 *     .bridge(new JacksonAnnotationBridge())
 *     .build();
 * }</pre>
 *
 * @see AnnotationBridge
 */
public class JacksonAnnotationBridge implements AnnotationBridge {

    /** Creates a new JacksonAnnotationBridge. */
    public JacksonAnnotationBridge() {}

    /** Last class's ignored property names from @JsonIgnoreProperties, published as one tuple. */
    private volatile IgnoredProperties ignoredProperties;

    private record IgnoredProperties(Class<?> type, Set<String> deserNames,
            Set<String> serNames, boolean ignoreUnknown) {}

    @Override
    public String resolveFieldName(AnnotatedElement element) {
        // Explicit renames only (issue #290 review): resolveFieldName stays
        // strictly for wire-name overrides, so naming strategies keep their
        // transform and accessor-placed renames are never shadowed by
        // bare @JsonProperty on the field. The bare-annotation opt-in for
        // the #95.2 gate is isExplicitProperty below.
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonProperty prop = candidate.getAnnotation(JsonProperty.class);
            if (prop != null && !prop.value().isEmpty()
                    && !JsonProperty.USE_DEFAULT_NAME.equals(prop.value())) {
                return prop.value();
            }
            JsonGetter getter = candidate.getAnnotation(JsonGetter.class);
            if (getter != null && !getter.value().isEmpty()) {
                return getter.value();
            }
            JsonSetter setter = candidate.getAnnotation(JsonSetter.class);
            if (setter != null && !setter.value().isEmpty()) {
                return setter.value();
            }
        }
        return null;
    }

    @Override
    public boolean isExplicitProperty(AnnotatedElement element) {
        // Bare @JsonProperty / @JsonGetter / @JsonSetter (issue #290 review):
        // presence on the field or accessors opts the property into detection
        // without changing its wire name.
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            if (candidate.getAnnotation(JsonProperty.class) != null
                    || candidate.getAnnotation(JsonGetter.class) != null
                    || candidate.getAnnotation(JsonSetter.class) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Class<?>[] resolveView(java.lang.annotation.Annotation annotation) {
        return annotation instanceof JsonView view ? view.value() : null;
    }

    @Override
    public Class<?>[] resolveViews(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonView view = candidate.getAnnotation(JsonView.class);
            if (view != null) return view.value();
        }
        return null;
    }

    @Override
    public String resolveRootName(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            com.fasterxml.jackson.annotation.JsonRootName ann =
                    level.getAnnotation(com.fasterxml.jackson.annotation.JsonRootName.class);
            if (ann != null) return ann.value();
        }
        return null;
    }

    @Override
    public io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec resolveUnwrapped(
            AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonUnwrapped ann =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonUnwrapped.class);
            if (ann != null) {
                // First annotation wins: an explicit enabled=false on the
                // target must override a mix-in/accessor marker.
                return ann.enabled()
                        ? new io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec(
                                ann.prefix(), ann.suffix())
                        : null;
            }
        }
        return null;
    }

    @Override
    public boolean isRawValue(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonRawValue ann =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonRawValue.class);
            if (ann != null) return ann.value();
        }
        return false;
    }

    @Override
    public String resolveManagedReferenceName(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonManagedReference ref =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonManagedReference.class);
            if (ref != null) {
                return ref.value().isEmpty() ? "defaultReference" : ref.value();
            }
        }
        return null;
    }

    @Override
    public String resolveBackReferenceName(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonBackReference ref =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonBackReference.class);
            if (ref != null) {
                return ref.value().isEmpty() ? "defaultReference" : ref.value();
            }
        }
        return null;
    }

    @Override
    public String resolveEnumDefaultConstant(Class<?> enumType) {
        String found = null;
        for (java.lang.reflect.Field field : enumType.getDeclaredFields()) {
            if (!field.isEnumConstant()) continue;
            if (field.getAnnotation(JsonEnumDefaultValue.class) == null) continue;
            if (found != null) {
                throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(
                        "@JsonEnumDefaultValue on " + enumType.getName()
                                + " is ambiguous: both " + found + " and "
                                + field.getName() + " are marked");
            }
            found = field.getName();
        }
        return found;
    }

    @Override
    public boolean isIgnored(AnnotatedElement element) {
        // Field-level @JsonIgnore (both directions, issue #288 review): a
        // mixed-in view may carry it on the TARGET's field/record backing
        // field or the MIX-IN's field — but never on an accessor:
        // accessor-placed @JsonIgnore splits ser/deser through
        // skipOnSerialize/skipOnDeserialize below.
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                AnnotatedElement effective = resolveToField(raw);
                // Field-shaped carriers only (Jackson semantics): accessor-
                // placed @JsonIgnore rides the ser/deser split instead —
                // resolving raw METHODS here would suppress both directions.
                if (!(effective instanceof Field)) continue;
                JsonIgnore ignore = effective.getAnnotation(JsonIgnore.class);
                if (ignore != null && ignore.value()) return true;
            }
        } else {
            AnnotatedElement effective = resolveToField(element);
            JsonIgnore ignore = effective.getAnnotation(JsonIgnore.class);
            if (ignore != null && ignore.value()) return true;
        }

        // Class-level @JsonIgnoreProperties at the DECLARING class: the
        // element context cannot see the MAPPED (subclass) type, so this
        // half answers same-class verdicts (the explicit-FIELDS contract);
        // the mapper's type-keyed resolveIgnoredProperties /
        // resolveIgnoredOnSerialize layer (issue #285 review) adds the
        // subclass-annotation coverage this cannot see.
        String fieldName = getFieldName(element);
        if (fieldName != null) {
            Class<?> declaringClass = getDeclaringClass(element);
            if (declaringClass != null) {
                IgnoredProperties ignored = getIgnoredPropertiesInfo(declaringClass);
                if (ignored.deserNames().contains(fieldName)
                        && ignored.serNames().contains(fieldName)) {
                    return true;
                }
            }
        }

        return false;
    }

    @Override
    public java.util.List<String> resolveAliases(AnnotatedElement element) {
        // Field aliases first, then accessor aliases (duplicates are
        // harmless — first present wins either way).
        var all = new java.util.ArrayList<String>();
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonAlias alias = candidate.getAnnotation(JsonAlias.class);
            if (alias != null && alias.value().length > 0) all.addAll(java.util.List.of(alias.value()));
        }
        return all;
    }

    @Override
    public JqOrder.Spec resolveOrder(Class<?> type) {
        // @JsonPropertyOrder lives in databind: match by simple name and
        // read members reflectively (covers Jackson 2 and 3). Inherited from
        // superclasses (issue #290 review, finding 3).
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
        for (java.lang.annotation.Annotation ann : level.getAnnotations()) {
            if (!ann.annotationType().getSimpleName().equals("JsonPropertyOrder")) continue;
            java.util.List<String> explicit = new java.util.ArrayList<>();
            boolean alphabetic = false;
            try {
                Object value = ann.annotationType().getMethod("value").invoke(ann);
                if (value instanceof String[] names) explicit.addAll(java.util.List.of(names));
                Object alpha = ann.annotationType().getMethod("alphabetic").invoke(ann);
                if (alpha instanceof Boolean b) alphabetic = b;
            } catch (NoSuchMethodException e) {
                continue;
            } catch (ReflectiveOperationException e) {
                throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(
                        "Cannot read @JsonPropertyOrder on " + type.getName(), e);
            }
            return new JqOrder.Spec(explicit, alphabetic);
        }
        }
        return null;
    }

    @Override
    public boolean isRequired(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonProperty prop = candidate.getAnnotation(JsonProperty.class);
            if (prop != null && prop.required()) return true;
        }
        return false;
    }

    @Override
    public JqInclude.Include resolveInclusion(AnnotatedElement element) {
        if (element instanceof Class<?>) {
            JqInclude.Include classLevel = resolveInclusionOn(element);
            if (classLevel != null) return classLevel;
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JqInclude.Include inclusion = resolveInclusionOn(candidate);
            if (inclusion != null) return inclusion;
        }
        return null;
    }

    /**
     * Nearest annotation in the superclass chain (issue #290): Jackson
     * inherits class-level mapping annotations from superclasses.
     */
    private static <A extends java.lang.annotation.Annotation> A inheritedAnnotation(
            Class<?> type, Class<A> annotationType) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            A ann = level.getAnnotation(annotationType);
            if (ann != null) return ann;
        }
        return null;
    }

    /** Inclusion for one annotated element (class or member), null when absent. */
    private static JqInclude.Include resolveInclusionOn(AnnotatedElement effective) {
        JsonInclude include = effective instanceof Class<?> cls
                ? inheritedAnnotation(cls, JsonInclude.class)
                : effective.getAnnotation(JsonInclude.class);
        if (include == null) return null;
        return switch (include.value()) {
            case ALWAYS -> JqInclude.Include.ALWAYS;
            case NON_NULL -> JqInclude.Include.NON_NULL;
            case NON_ABSENT -> JqInclude.Include.NON_ABSENT;
            case NON_EMPTY -> JqInclude.Include.NON_EMPTY;
            case NON_DEFAULT -> JqInclude.Include.NON_DEFAULT;
            default -> null; // CUSTOM, USE_DEFAULTS — not mapped
        };
    }

    @Override
    public JqFormat.Spec resolveFormat(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonFormat format = candidate.getAnnotation(JsonFormat.class);
            if (format == null) continue;
            String pattern = format.pattern();
            if (pattern.isEmpty()) continue;
            return new JqFormat.Spec(pattern, normalizeDefault(format.timezone()),
                    normalizeDefault(format.locale()));
        }
        return null;
    }

    @Override
    public io.hyperfoil.tools.jjq.mapper.JqFormat.Shape resolveShape(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonFormat format = candidate.getAnnotation(JsonFormat.class);
            if (format == null) continue;
            // Only STRING and NUMBER change the wire form (verified on databind
            // 2.18: patterns are ignored on serialization, other shapes are
            // no-ops) — the rest arrive as ANY.
            return switch (format.shape()) {
                case STRING -> io.hyperfoil.tools.jjq.mapper.JqFormat.Shape.STRING;
                case NUMBER -> io.hyperfoil.tools.jjq.mapper.JqFormat.Shape.NUMBER;
                default -> io.hyperfoil.tools.jjq.mapper.JqFormat.Shape.ANY;
            };
        }
        return null;
    }

    /** Jackson uses "##default" for unset members; house defaults apply instead. */
    private static String normalizeDefault(String value) {
        return (value == null || value.equals("##default")) ? "" : value;
    }

    @Override
    public JqNaming.Strategy resolveNaming(Class<?> type) {
        // Jackson's @JsonNaming lives in databind (naming strategy classes
        // too), which this module deliberately does not depend on — match by
        // simple name and map the well-known strategies (covers Jackson 2+3).
        // Inherited from superclasses (issue #290). Anything custom (or
        // absent) returns null: naming stays identity.
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
        for (java.lang.annotation.Annotation ann : level.getAnnotations()) {
            if (!ann.annotationType().getSimpleName().equals("JsonNaming")) continue;
            String strategyClass;
            try {
                Object value = ann.annotationType().getMethod("value").invoke(ann);
                if (!(value instanceof Class<?> c)) return null;
                strategyClass = c.getSimpleName();
            } catch (ReflectiveOperationException e) {
                return null;
            }
            return switch (strategyClass) {
                case "SnakeCaseStrategy" -> JqNaming.Strategy.SNAKE_CASE;
                case "UpperSnakeCaseStrategy" -> JqNaming.Strategy.UPPER_SNAKE_CASE;
                case "LowerCamelCaseStrategy" -> JqNaming.Strategy.LOWER_CAMEL_CASE;
                case "UpperCamelCaseStrategy" -> JqNaming.Strategy.UPPER_CAMEL_CASE;
                case "LowerCaseStrategy" -> JqNaming.Strategy.LOWER_CASE;
                case "KebabCaseStrategy" -> JqNaming.Strategy.KEBAB_CASE;
                case "LowerDotCaseStrategy" -> JqNaming.Strategy.LOWER_DOT_CASE;
                default -> null;
            };
        }
        }
        return null;
    }

    @Override
    public boolean skipOnSerialize(AnnotatedElement element) {
        if (resolveAccess(element) == JsonProperty.Access.WRITE_ONLY) return true;
        // @JsonIgnoreProperties at the declaring class, ser direction
        // (allowGetters waives; issue #285): same-class verdicts here, and
        // the mapper's type-keyed layer covers subclass annotations on
        // inherited fields.
        String fieldName = getFieldName(element);
        Class<?> declaringClass = getDeclaringClass(element);
        if (fieldName != null && declaringClass != null
                && getIgnoredPropertiesInfo(declaringClass).serNames().contains(fieldName)) {
            return true;
        }
        // @JsonBackReference suppresses serialization (issue #291): the
        // back-pointer in a bidirectional parent-child graph never appears
        // on the wire (infinite recursion guard). Deserialization sets it
        // from the enclosing instance via BackReferenceContext, not JSON.
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonBackReference backRef =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonBackReference.class);
            if (backRef != null) return true;
        }
        // @JsonIgnore on the getter suppresses serialization only (Jackson split semantics)
        return hasAccessorIgnore(element, true);
    }

    @Override
    public boolean skipOnDeserialize(AnnotatedElement element) {
        if (resolveAccess(element) == JsonProperty.Access.READ_ONLY) return true;
        // @JsonIgnoreProperties at the declaring class, deser direction
        // (allowSetters waives; issue #285): same-class verdicts here, and
        // the mapper's type-keyed layer covers subclass annotations on
        // inherited fields.
        String fieldName = getFieldName(element);
        Class<?> declaringClass = getDeclaringClass(element);
        if (fieldName != null && declaringClass != null
                && getIgnoredPropertiesInfo(declaringClass).deserNames().contains(fieldName)) {
            return true;
        }
        // @JsonBackReference suppresses JSON-based deserialization (issue
        // #291): the value comes from the enclosing instance via
        // BackReferenceContext, not from the wire.
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            com.fasterxml.jackson.annotation.JsonBackReference backRef =
                    candidate.getAnnotation(com.fasterxml.jackson.annotation.JsonBackReference.class);
            if (backRef != null) return true;
        }
        // @JsonIgnore on the setter suppresses deserialization only (Jackson split semantics)
        return hasAccessorIgnore(element, false);
    }

    @Override
    public boolean includeGetters(Class<?> type) {
        JsonAutoDetect autoDetect = inheritedAnnotation(type, JsonAutoDetect.class);
        return autoDetect == null
                || autoDetect.getterVisibility() != JsonAutoDetect.Visibility.NONE;
    }

    @Override
    public boolean includeIsGetters(Class<?> type) {
        JsonAutoDetect autoDetect = inheritedAnnotation(type, JsonAutoDetect.class);
        return autoDetect == null
                || autoDetect.isGetterVisibility() != JsonAutoDetect.Visibility.NONE;
    }

    @Override
    public boolean includeField(Class<?> type, int modifiers) {
        // Per-field visibility check (issue #290 review, finding 2):
        // NON_PRIVATE reads package-private and protected but NOT private;
        // PUBLIC_ONLY (the default) excludes everything non-public;
        // NONE excludes ALL fields; ANY includes private.
        JsonAutoDetect autoDetect = inheritedAnnotation(type, JsonAutoDetect.class);
        if (autoDetect == null) return false;
        switch (autoDetect.fieldVisibility()) {
            case ANY -> { return true; }
            case NON_PRIVATE -> { return !java.lang.reflect.Modifier.isPrivate(modifiers); }
            case PROTECTED_AND_PUBLIC -> { return java.lang.reflect.Modifier.isProtected(modifiers); }
            default -> { return false; }
        }
    }

    @Override
    public boolean includePublicFields(Class<?> type) {
        JsonAutoDetect autoDetect = inheritedAnnotation(type, JsonAutoDetect.class);
        return autoDetect == null
                || autoDetect.fieldVisibility() != JsonAutoDetect.Visibility.NONE;
    }

    @Override
    public java.util.List<CustomAccessor> resolveCustomAccessors(Class<?> type) {
        var result = new java.util.ArrayList<CustomAccessor>();
        var seen = new java.util.HashSet<String>();
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (java.lang.reflect.Method m : level.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()
                        || java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                String sig = m.getName() + "/" + m.getParameterCount();
                if (!seen.add(sig)) continue;
                JsonGetter getter = m.getAnnotation(JsonGetter.class);
                if (getter != null && m.getParameterCount() == 0 && m.getReturnType() != void.class) {
                    boolean explicit = !getter.value().isEmpty();
                    String name = explicit ? getter.value() : deriveGetterPropertyName(m);
                    result.add(new CustomAccessor(name, explicit, m, true));
                }
                JsonSetter setter = m.getAnnotation(JsonSetter.class);
                if (setter != null && m.getParameterCount() == 1) {
                    boolean explicit = !setter.value().isEmpty();
                    String name = explicit ? setter.value() : deriveSetterPropertyName(m);
                    result.add(new CustomAccessor(name, explicit, m, false));
                }
            }
        }
        return result;
    }

    private static String deriveGetterPropertyName(java.lang.reflect.Method m) {
        String name = m.getName();
        if (name.startsWith("get") && name.length() > 3) {
            return Character.toLowerCase(name.charAt(3)) + name.substring(4);
        }
        if (name.startsWith("is") && name.length() > 2
                && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
            return Character.toLowerCase(name.charAt(2)) + name.substring(3);
        }
        return name;
    }

    private static String deriveSetterPropertyName(java.lang.reflect.Method m) {
        String name = m.getName();
        if (name.startsWith("set") && name.length() > 3) {
            return Character.toLowerCase(name.charAt(3)) + name.substring(4);
        }
        return name;
    }

    /**
     * Check a conventional accessor (getX/isX for reads, setX for writes) for
     * an explicit {@code @JsonIgnore}. Field-level handling is unchanged.
     */
    private static boolean hasAccessorIgnore(AnnotatedElement element, boolean getter) {
        // Mixed-in views scan each member's own accessor universe (issue
        // #288 review): the TARGET's getter/setter split first (this is
        // the regression guard — it must keep working when a mix-in
        // touches the same property), then the mix-in's fields and raw
        // accessor methods, so a mix-in getter's @JsonIgnore suppresses
        // serialization ONLY and a setter's deserialization only.
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            for (AnnotatedElement raw : mix.propertyElements()) {
                if (hasAccessorIgnore(raw, getter)) return true;
            }
            return false;
        }
        if (element instanceof java.lang.reflect.Method m) {
            // Interface-style mix-in accessor: the method itself carries
            // @JsonIgnore; classify by shape (any 0-arg member reads, any
            // 1-arg set-prefixed member writes — record-component-style
            // accessors count as getters).
            JsonIgnore ignore = m.getAnnotation(JsonIgnore.class);
            if (ignore == null || !ignore.value()) return false;
            if (getter) return m.getParameterCount() == 0;
            return m.getParameterCount() == 1 && m.getName().startsWith("set");
        }
        Class<?> declaring = getDeclaringClass(element);
        String fieldName = getFieldName(element);
        if (declaring == null || fieldName == null) return false;
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        for (java.lang.reflect.Method m : declaring.getMethods()) {
            boolean match;
            if (getter) {
                match = (m.getName().equals("get" + capitalized) || m.getName().equals("is" + capitalized))
                        && m.getParameterCount() == 0;
            } else {
                match = m.getName().equals("set" + capitalized) && m.getParameterCount() == 1;
            }
            if (match) {
                JsonIgnore ignore = m.getAnnotation(JsonIgnore.class);
                if (ignore != null) return ignore.value();
            }
        }
        return false;
    }

    /** Read Jackson's @JsonProperty(access): field first, then accessors (field wins). */
    private static JsonProperty.Access resolveAccess(AnnotatedElement element) {
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            JsonProperty prop = candidate.getAnnotation(JsonProperty.class);
            if (prop != null && prop.access() != JsonProperty.Access.AUTO) return prop.access();
        }
        return JsonProperty.Access.AUTO;
    }

    /**
     * Annotation-bearing elements for a property: the field itself, then
     * conventional accessors (getter before setter). Jackson reads
     * annotations from any of field/getter/setter — field wins.
     */
    private static java.util.List<AnnotatedElement> selfThenAccessors(AnnotatedElement element) {
        // Mix-ins (issue #288): flatten the property element list — the
        // target's stack first, then each mix-in member's own stack — so
        // mixed-in annotations resolve with the same field-then-accessor
        // scan as target-side placements, target's own metadata winning by
        // order.
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            var flattened = new java.util.ArrayList<AnnotatedElement>(8);
            for (AnnotatedElement raw : mix.propertyElements()) {
                for (AnnotatedElement stacked : selfThenAccessors(raw)) {
                    if (!flattened.contains(stacked)) flattened.add(stacked);
                }
            }
            return flattened;
        }
        var all = new java.util.ArrayList<AnnotatedElement>(4);
        all.add(resolveToField(element));
        Class<?> declaring = getDeclaringClass(element);
        String fieldName = getFieldName(element);
        if (declaring != null && fieldName != null && !fieldName.isEmpty()) {
            all.addAll(accessorsFirst(declaring, fieldName, getFieldType(element)));
        }
        return all;
    }

    /**
     * Conventional accessors for a property, getter first: {@code getX()},
     * {@code isX()} for booleans (the component method itself for records),
     * then the single-argument {@code setX(...)}.
     */
    private static java.util.List<java.lang.reflect.Method> accessorsFirst(
            Class<?> declaring, String fieldName, Class<?> fieldType) {
        var found = new java.util.ArrayList<java.lang.reflect.Method>(3);
        if (declaring.isRecord()) {
            try {
                found.add(declaring.getMethod(fieldName));
            } catch (NoSuchMethodException ignored) {
                // No explicit accessor — field annotations rule alone.
            }
            return found;
        }
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        try {
            found.add(declaring.getMethod("get" + capitalized));
        } catch (NoSuchMethodException ignored) {
            // No getter — fall through to isX/setX.
        }
        if (fieldType == boolean.class || fieldType == Boolean.class) {
            try {
                java.lang.reflect.Method is = declaring.getMethod("is" + capitalized);
                if (!found.contains(is)) found.add(is);
            } catch (NoSuchMethodException ignored) {
                // No is-getter either.
            }
        }
        for (java.lang.reflect.Method m : declaring.getMethods()) {
            if (m.getName().equals("set" + capitalized) && m.getParameterCount() == 1) {
                found.add(m);
                break;
            }
        }
        return found;
    }

    /** Declared field type for accessor matching (records: the component type). */
    private static Class<?> getFieldType(AnnotatedElement element) {
        if (element instanceof RecordComponent rc) return rc.getType();
        if (element instanceof Field f) return f.getType();
        return Object.class;
    }

    @Override
    public io.hyperfoil.tools.jjq.mapper.PolyConfig resolvePolymorphism(Class<?> type) {
        // Supported subset: As.PROPERTY (injected) and As.EXISTING_PROPERTY
        // (field-driven) with Id.NAME. Direct annotation on `type` applies
        // unconditionally; inherited superclass/interface lookup applies only
        // when `type` is itself abstract or an interface (concrete subtypes
        // bind via ClassMapping and resolve their discriminator via
        // PolyMapping.resolvePolyMember).
        com.fasterxml.jackson.annotation.JsonTypeInfo info =
                type.getAnnotation(com.fasterxml.jackson.annotation.JsonTypeInfo.class);
        com.fasterxml.jackson.annotation.JsonSubTypes subs =
                type.getAnnotation(com.fasterxml.jackson.annotation.JsonSubTypes.class);
        boolean inherited = false;
        if ((info == null || subs == null)
                && (type.isInterface() || java.lang.reflect.Modifier.isAbstract(type.getModifiers()))) {
            var seen = new java.util.HashSet<Class<?>>();
            var queue = new java.util.ArrayDeque<Class<?>>();
            queue.add(type);
            while (!queue.isEmpty() && (info == null || subs == null)) {
                Class<?> cur = queue.removeFirst();
                if (!seen.add(cur)) continue;
                if (cur != type) {
                    if (info == null) {
                        info = cur.getAnnotation(com.fasterxml.jackson.annotation.JsonTypeInfo.class);
                        if (info != null) inherited = true;
                    }
                    if (subs == null) {
                        subs = cur.getAnnotation(com.fasterxml.jackson.annotation.JsonSubTypes.class);
                        if (subs != null) inherited = true;
                    }
                }
                Class<?> sup = cur.getSuperclass();
                if (sup != null && sup != Object.class) queue.addLast(sup);
                for (Class<?> iface : cur.getInterfaces()) queue.addLast(iface);
            }
        }
        if (info == null) return null;
        if (info.use() != com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME) return null;
        boolean existingProperty;
        if (info.include() == com.fasterxml.jackson.annotation.JsonTypeInfo.As.PROPERTY) {
            existingProperty = false;
        } else if (info.include() == com.fasterxml.jackson.annotation.JsonTypeInfo.As.EXISTING_PROPERTY) {
            existingProperty = true;
        } else {
            return null;
        }
        String property = info.property();
        // Jackson defaults the discriminator to "@type" (issue #293).
        if (property == null || property.isEmpty()) property = "@type";
        if (subs == null || subs.value().length == 0) return null;
        var wireToSub = new java.util.LinkedHashMap<String, Class<?>>();
        for (var sub : subs.value()) {
            if (inherited && !type.isAssignableFrom(sub.value())) continue;
            // Primary wire name first (serialization discriminator), then
            // aliases. `name` wins over @JsonTypeName; names-only subtypes
            // use their first alias as primary and never synthesize the
            // simple class name (issue #293 review).
            var wires = new java.util.ArrayList<String>(1 + sub.names().length);
            if (sub.name() != null && !sub.name().isEmpty()) wires.add(sub.name());
            com.fasterxml.jackson.annotation.JsonTypeName typeName =
                    sub.value().getAnnotation(com.fasterxml.jackson.annotation.JsonTypeName.class);
            if (wires.isEmpty() && typeName != null && !typeName.value().isEmpty()) {
                wires.add(typeName.value());
            }
            for (String alias : sub.names()) {
                if (alias != null && !alias.isEmpty()) wires.add(alias);
            }
            if (wires.isEmpty()) wires.add(sub.value().getSimpleName());
            for (String wire : wires) {
                Class<?> previous = wireToSub.putIfAbsent(wire, sub.value());
                if (previous != null && previous != sub.value()) {
                    throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(
                            "@JsonSubTypes on " + type.getName()
                                    + ": duplicate type name '" + wire + "'");
                }
            }
        }
        if (wireToSub.isEmpty()) return null;
        return new io.hyperfoil.tools.jjq.mapper.PolyConfig(property, wireToSub, existingProperty);
    }

    @Override
    public Class<?> resolveDeserializeAs(AnnotatedElement element) {
        return reflectJsonDeserializeClassMember(element, "as");
    }

    @Override
    public Class<?> resolveDeserializeContentAs(AnnotatedElement element) {
        return reflectJsonDeserializeClassMember(element, "contentAs");
    }

    private static Class<?> reflectJsonDeserializeClassMember(AnnotatedElement element, String member) {
        if (element instanceof Class<?> cls) {
            for (Class<?> level = cls; level != null && level != Object.class;
                    level = level.getSuperclass()) {
                Class<?> found = readJsonDeserializeClassMember(level, member);
                if (found != null) return found;
            }
            return null;
        }
        for (AnnotatedElement candidate : selfThenAccessors(element)) {
            Class<?> found = readJsonDeserializeClassMember(candidate, member);
            if (found != null) return found;
        }
        return null;
    }

    private static Class<?> readJsonDeserializeClassMember(AnnotatedElement target, String member) {
        for (java.lang.annotation.Annotation ann : target.getAnnotations()) {
            if (!ann.annotationType().getSimpleName().equals("JsonDeserialize")) continue;
            java.lang.reflect.Method m;
            try {
                m = ann.annotationType().getMethod(member);
            } catch (NoSuchMethodException e) {
                continue;
            }
            try {
                Object value = m.invoke(ann);
                if (value instanceof Class<?> c && c != Void.class) return c;
                return null;
            } catch (ReflectiveOperationException e) {
                throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(
                        "Cannot read @JsonDeserialize(" + member + ") on " + target, e);
            }
        }
        return null;
    }

    @Override
    public io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge.BuilderDecl resolveBuilder(Class<?> type) {
        // @JsonDeserialize(builder=...) selects the builder class; the
        // @JsonPOJOBuilder on that class names the terminal method and the
        // property prefix (Jackson defaults: build/with). Both live in
        // jackson-databind, which this module deliberately does not depend
        // on — read reflectively so the bridge stays annotations-only.
        Class<?> builderClass = reflectJsonDeserializeBuilder(type);
        if (builderClass == null) return null;
        String build = "build";
        String prefix = "with";
        for (java.lang.annotation.Annotation ann : builderClass.getAnnotations()) {
            if (ann.annotationType().getSimpleName().equals("JsonPOJOBuilder")) {
                String buildName = invokeStringMember(ann, "buildMethodName");
                if (buildName != null && !buildName.isEmpty() && !"<none>".equals(buildName)) {
                    build = buildName;
                }
                String withPrefix = invokeStringMember(ann, "withPrefix");
                // An empty withPrefix is meaningful (issue #285): Lombok
                // @Builder/@Jacksonized fluent setters are name(v), not
                // withName(v) — only the "<none>" sentinel keeps the default.
                if (withPrefix != null && !"<none>".equals(withPrefix)) {
                    prefix = withPrefix;
                }
            }
        }
        return new io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge.BuilderDecl(
                builderClass, "", prefix, build);
    }

    /** Read {@code @JsonDeserialize(builder)} reflectively (databind optional). */
    private static Class<?> reflectJsonDeserializeBuilder(Class<?> type) {
        // Simple-name match covers Jackson 2 (com.fasterxml) and 3 (tools.jackson).
        for (java.lang.annotation.Annotation ann : type.getAnnotations()) {
            if (!ann.annotationType().getSimpleName().equals("JsonDeserialize")) continue;
            java.lang.reflect.Method builderMethod;
            try {
                builderMethod = ann.annotationType().getMethod("builder");
            } catch (NoSuchMethodException e) {
                continue;
            }
            try {
                Object value = builderMethod.invoke(ann);
                if (value instanceof Class<?> c && c != Void.class) return c;
                return null;
            } catch (ReflectiveOperationException e) {
                throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(
                        "Cannot read @JsonDeserialize(builder) on " + type.getName(), e);
            }
        }
        return null;
    }

    /** Invoke a no-arg String member on a reflectively-read annotation. */
    private static String invokeStringMember(java.lang.annotation.Annotation ann, String member) {
        try {
            Object value = ann.annotationType().getMethod(member).invoke(ann);
            return value instanceof String s ? s : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @Override
    public String resolveIdentity(Class<?> type) {
        // Property generators only: the id lives in a named JSON property
        // both directions. Sequence/UUID/custom generators are out of scope
        // (null keeps today's behavior).
        JsonIdentityInfo info = type.getAnnotation(JsonIdentityInfo.class);
        if (info == null) return null;
        if (info.generator() != ObjectIdGenerators.PropertyGenerator.class) return null;
        return info.property();
    }

    @Override
    public java.lang.reflect.Method resolveAnySetter(Class<?> type) {
        var seen = new java.util.HashSet<String>();
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (java.lang.reflect.Method m : level.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()
                        || java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        || m.getParameterCount() != 2
                        || m.getParameterTypes()[0] != String.class) {
                    continue;
                }
                boolean isPrivate = java.lang.reflect.Modifier.isPrivate(m.getModifiers());
                String sig = m.getName() + "(" + m.getParameterTypes()[1].getName() + ")";
                if (!isPrivate && !seen.add(sig)) continue;
                JsonAnySetter ann = m.getAnnotation(JsonAnySetter.class);
                if (ann != null && ann.enabled()) {
                    return m;
                }
            }
        }
        return null;
    }

    @Override
    public java.lang.reflect.Field resolveAnySetterField(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Field f : level.getDeclaredFields()) {
                JsonAnySetter ann = f.getAnnotation(JsonAnySetter.class);
                if (ann != null && ann.enabled()
                        && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    return f;
                }
            }
        }
        return null;
    }

    @Override
    public java.lang.reflect.Method resolveAnyGetter(Class<?> type) {
        var seen = new java.util.HashSet<String>();
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (java.lang.reflect.Method m : level.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()
                        || java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        || m.getParameterCount() != 0) {
                    continue;
                }
                boolean isPrivate = java.lang.reflect.Modifier.isPrivate(m.getModifiers());
                if (!isPrivate && !seen.add(m.getName())) continue;
                JsonAnyGetter ann = m.getAnnotation(JsonAnyGetter.class);
                if (ann != null && ann.enabled()) {
                    return m;
                }
            }
        }
        return null;
    }

    @Override
    public java.lang.reflect.Field resolveAnyGetterField(Class<?> type) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Field f : level.getDeclaredFields()) {
                JsonAnyGetter ann = f.getAnnotation(JsonAnyGetter.class);
                if (ann != null && ann.enabled()
                        && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    return f;
                }
            }
        }
        return null;
    }

    @Override
    public java.lang.reflect.Method resolveJsonValueAccessor(Class<?> type) {
        // Issue #290: @JsonValue can sit on public methods (existing),
        // non-public methods (declared, walking the hierarchy), record
        // accessor methods (public, seen via getMethods), or FIELDS — Jackson
        // reads the field when no accessor method exists, so a field annotation
        // with a conventional getter resolves through the getter.
        //
        // Public methods first (most common, covers record accessors).
        for (java.lang.reflect.Method m : type.getMethods()) {
            JsonValue ann = m.getAnnotation(JsonValue.class);
            if (ann != null && ann.value() && m.getParameterCount() == 0
                    && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                return m;
            }
        }
        // Non-public methods: declared methods on each class level.
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (java.lang.reflect.Method m : level.getDeclaredMethods()) {
                JsonValue ann = m.getAnnotation(JsonValue.class);
                if (ann != null && ann.value() && m.getParameterCount() == 0
                        && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    return m;
                }
            }
        }
        // Field-level @JsonValue: find a conventional getter on the MAPPED
        // TYPE (issue #290 review, finding 2): type.getMethod searches the
        // full hierarchy, so a subclass getter for an inherited @JsonValue
        // field resolves. Getterless field-level @JsonValue is deferred
        // (the SPI contract returns Method, not Field; Jackson reads the
        // field directly — a future resolveJsonValueField SPI can cover it).
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (java.lang.reflect.Field f : level.getDeclaredFields()) {
                JsonValue ann = f.getAnnotation(JsonValue.class);
                if (ann == null || !ann.value()
                        || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                String cap = Character.toUpperCase(f.getName().charAt(0)) + f.getName().substring(1);
                try {
                    java.lang.reflect.Method getter = type.getMethod("get" + cap);
                    if (getter.getParameterCount() == 0
                            && !java.lang.reflect.Modifier.isStatic(getter.getModifiers())) {
                        return getter;
                    }
                } catch (NoSuchMethodException e) {
                    // No conventional getter on the mapped type.
                }
                Class<?> ft = f.getType();
                if (ft == boolean.class || ft == Boolean.class) {
                    try {
                        java.lang.reflect.Method isGetter = type.getMethod("is" + cap);
                        if (isGetter.getParameterCount() == 0
                                && !java.lang.reflect.Modifier.isStatic(isGetter.getModifiers())) {
                            return isGetter;
                        }
                    } catch (NoSuchMethodException ignored) {
                        // Neither getX nor isX.
                    }
                }
            }
        }
        return null;
    }

    @Override
    public boolean ignoresUnknownProperties(Class<?> type) {
        return getIgnoredPropertiesInfo(type).ignoreUnknown();
    }

    @Override
    public java.util.Optional<Boolean> explicitCreatorDelegation(
            java.lang.reflect.Executable creator) {
        JsonCreator ann = creator.getAnnotation(JsonCreator.class);
        if (ann == null) return java.util.Optional.empty();
        if (ann.mode() == JsonCreator.Mode.DELEGATING) return java.util.Optional.of(true);
        if (ann.mode() == JsonCreator.Mode.PROPERTIES) return java.util.Optional.of(false);
        return java.util.Optional.empty();
    }

    @Override
    public java.lang.reflect.Executable resolveJsonCreator(Class<?> type) {
        // Jackson DEFAULT parity: single-arg (delegating) or multi-arg
        // (properties); explicit PROPERTIES the same; explicit DELEGATING
        // needs exactly one argument. Property-based creators bind via
        // @JsonProperty/@JqName parameter names (CreatorSpec).
        // Declared methods of the type ONLY (issue #285 review): creators
        // are not inherited in Jackson — a superclass factory must not
        // bind subclasses (its declaring-class lookup fails anyway) — but
        // package-private and private static factories on the type itself
        // are legal, exactly like the getDeclaredConstructors() pass below.
        for (java.lang.reflect.Method m : type.getDeclaredMethods()) {
            JsonCreator ann = m.getAnnotation(JsonCreator.class);
            if (ann == null || !java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            if (ann.mode() == JsonCreator.Mode.PROPERTIES && m.getParameterCount() >= 1) return m;
            if (ann.mode() == JsonCreator.Mode.DELEGATING && m.getParameterCount() == 1) return m;
            if (ann.mode() == JsonCreator.Mode.DEFAULT && m.getParameterCount() >= 1) return m;
        }
        for (java.lang.reflect.Constructor<?> c : type.getDeclaredConstructors()) {
            JsonCreator ann = c.getAnnotation(JsonCreator.class);
            if (ann == null) continue;
            if (ann.mode() == JsonCreator.Mode.PROPERTIES && c.getParameterCount() >= 1) return c;
            if (ann.mode() == JsonCreator.Mode.DELEGATING && c.getParameterCount() == 1) return c;
            if (ann.mode() == JsonCreator.Mode.DEFAULT && c.getParameterCount() >= 1) return c;
        }
        return null;
    }

    @Override
    public Set<String> resolveIgnoredProperties(Class<?> type) {
        return getIgnoredPropertiesInfo(type).deserNames();
    }

    /**
     * The ser-direction set resolved on the MAPPED type (issue #285
     * review): {@code allowGetters} waives the listed names, exactly as
     * {@code allowSetters} waives the deser set.
     */
    @Override
    public Set<String> resolveIgnoredOnSerialize(Class<?> type) {
        return getIgnoredPropertiesInfo(type).serNames();
    }

    private IgnoredProperties getIgnoredPropertiesInfo(Class<?> type) {
        IgnoredProperties cached = ignoredProperties;
        if (cached != null && cached.type() == type) {
            return cached;
        }
        Class<?> sup = type.getSuperclass();
        Class<?>[] ifaces = type.getInterfaces();
        if ((sup == null || sup == Object.class || sup == Record.class) && ifaces.length == 0) {
            JsonIgnoreProperties props = type.getAnnotation(JsonIgnoreProperties.class);
            Set<String> allSet;
            Set<String> deserSet;
            Set<String> serSet;
            boolean ignoreUnknown = false;
            if (props != null && props.value().length > 0) {
                var dedup = new java.util.LinkedHashSet<String>(props.value().length);
                java.util.Collections.addAll(dedup, props.value());
                allSet = Set.copyOf(dedup);
                deserSet = props.allowSetters() ? Set.of() : allSet;
                serSet = props.allowGetters() ? Set.of() : allSet;
                ignoreUnknown = props.ignoreUnknown();
            } else {
                allSet = Set.of();
                deserSet = Set.of();
                serSet = Set.of();
                ignoreUnknown = props != null && props.ignoreUnknown();
            }
            IgnoredProperties result = new IgnoredProperties(type, deserSet, serSet, ignoreUnknown);
            ignoredProperties = result;
            return result;
        }
        java.util.Set<String> all = null;
        java.util.Set<String> deser = null;
        java.util.Set<String> ser = null;
        boolean ignoreUnknown = false;
        var seen = new java.util.HashSet<Class<?>>();
        var queue = new java.util.ArrayDeque<Class<?>>();
        for (Class<?> c = type; c != null && c != Object.class && c != Record.class; c = c.getSuperclass()) {
            queue.addLast(c);
        }
        while (!queue.isEmpty()) {
            Class<?> c = queue.removeFirst();
            if (!seen.add(c)) continue;
            JsonIgnoreProperties props = c.getAnnotation(JsonIgnoreProperties.class);
            if (props != null) {
                ignoreUnknown |= props.ignoreUnknown();
                if (props.value().length > 0) {
                    if (all == null) all = new java.util.LinkedHashSet<>();
                    java.util.Collections.addAll(all, props.value());
                    if (!props.allowSetters()) {
                        if (deser == null) deser = new java.util.LinkedHashSet<>();
                        java.util.Collections.addAll(deser, props.value());
                    }
                    if (!props.allowGetters()) {
                        if (ser == null) ser = new java.util.LinkedHashSet<>();
                        java.util.Collections.addAll(ser, props.value());
                    }
                }
            }
            for (Class<?> iface : c.getInterfaces()) {
                queue.addLast(iface);
            }
        }
        Set<String> allSet = all != null ? Set.copyOf(all) : Set.of();
        Set<String> deserSet = (deser == null) ? Set.of()
                : (deser.size() == allSet.size() ? allSet : Set.copyOf(deser));
        Set<String> serSet = (ser == null) ? Set.of()
                : (ser.size() == allSet.size() ? allSet : Set.copyOf(ser));
        // allSet only feeds the directional sets above; the scoped record
        // keeps the type, the two directional sets, and ignoreUnknown.
        IgnoredProperties result = new IgnoredProperties(type, deserSet, serSet, ignoreUnknown);
        ignoredProperties = result;
        return result;
    }

    /**
     * For RecordComponents, Jackson annotations (which target FIELD, not RECORD_COMPONENT)
     * land on the underlying field. Resolve the element to the field for annotation reading.
     */
    private static AnnotatedElement resolveToField(AnnotatedElement element) {
        // Mixed-in views resolve through the TARGET member (issue #288
        // review): record components keep their backing-field fallback —
        // resolveToField(mixedElement) must not skip it.
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            return resolveToField(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) {
            try {
                return rc.getDeclaringRecord().getDeclaredField(rc.getName());
            } catch (NoSuchFieldException e) {
                return element; // fallback
            }
        }
        return element;
    }

    private static String getFieldName(AnnotatedElement element) {
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            return getFieldName(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) return rc.getName();
        if (element instanceof Field f) return f.getName();
        return null;
    }

    /**
     * Every Jackson annotation this bridge reads (issue #279): build-time
     * pre-filtering classloads a candidate only when one of these appears
     * in its Jandex class info. Must stay a superset of the annotations
     * referenced above — see {@link AnnotationBridge#annotationNames()}.
     *
     * <p>Note the databind-only annotations: {@code @JsonPropertyOrder},
     * {@code @JsonNaming}, {@code @JsonDeserialize}, and
     * {@code @JsonPOJOBuilder} are matched by simple name above (they live
     * in an optional dependency and moved packages between Jackson 2
     * {@code com.fasterxml.jackson.databind.annotation} and Jackson 3
     * {@code tools.jackson.databind.annotation}), so both placements are
     * listed.</p>
     */
    @Override
    public java.util.Set<String> annotationNames() {
        return java.util.Set.of(
                "com.fasterxml.jackson.annotation.JsonAlias",
                "com.fasterxml.jackson.annotation.JsonAnyGetter",
                "com.fasterxml.jackson.annotation.JsonAnySetter",
                "com.fasterxml.jackson.annotation.JsonAutoDetect",
                "com.fasterxml.jackson.annotation.JsonBackReference",
                "com.fasterxml.jackson.annotation.JsonCreator",
                "com.fasterxml.jackson.annotation.JsonManagedReference",
                "com.fasterxml.jackson.annotation.JsonEnumDefaultValue",
                "com.fasterxml.jackson.annotation.JsonFormat",
                "com.fasterxml.jackson.annotation.JsonGetter",
                "com.fasterxml.jackson.annotation.JsonIdentityInfo",
                "com.fasterxml.jackson.annotation.JsonIgnore",
                "com.fasterxml.jackson.annotation.JsonIgnoreProperties",
                "com.fasterxml.jackson.annotation.JsonInclude",
                "com.fasterxml.jackson.annotation.JsonProperty",
                "com.fasterxml.jackson.annotation.JsonRawValue",
                "com.fasterxml.jackson.annotation.JsonRootName",
                "com.fasterxml.jackson.annotation.JsonPropertyOrder",
                "com.fasterxml.jackson.annotation.JsonSetter",
                "com.fasterxml.jackson.annotation.JsonSubTypes",
                "com.fasterxml.jackson.annotation.JsonTypeInfo",
                "com.fasterxml.jackson.annotation.JsonTypeName",
                "com.fasterxml.jackson.annotation.JsonUnwrapped",
                "com.fasterxml.jackson.annotation.JsonValue",
                "com.fasterxml.jackson.annotation.JsonView",
                "com.fasterxml.jackson.databind.annotation.JsonDeserialize",
                "com.fasterxml.jackson.databind.annotation.JsonNaming",
                "com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder",
                "tools.jackson.databind.annotation.JsonDeserialize",
                "tools.jackson.databind.annotation.JsonNaming",
                "tools.jackson.databind.annotation.JsonPOJOBuilder");
    }

    private static Class<?> getDeclaringClass(AnnotatedElement element) {
        // Mixed-in views answer with the TARGET's declaring class (issue
        // #288 review): the @JsonIgnoreProperties scan reads the target
        // hierarchy, and the accessor scan below reads the target's own
        // getters/setters — unchanged by mix-ins.
        if (element instanceof io.hyperfoil.tools.jjq.mapper.spi.MixedProperty mix) {
            return getDeclaringClass(mix.propertyElements().get(0));
        }
        if (element instanceof RecordComponent rc) return rc.getDeclaringRecord();
        if (element instanceof Field f) return f.getDeclaringClass();
        return null;
    }
}
