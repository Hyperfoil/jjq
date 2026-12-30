package io.hyperfoil.tools.jjq.mapper.processor;

import io.hyperfoil.tools.jjq.mapper.JqAdapter;
import io.hyperfoil.tools.jjq.mapper.JqBuilder;
import io.hyperfoil.tools.jjq.mapper.JqConverter;
import io.hyperfoil.tools.jjq.mapper.JqCreator;
import io.hyperfoil.tools.jjq.mapper.JqEnum;
import io.hyperfoil.tools.jjq.mapper.JqId;
import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqRootName;
import io.hyperfoil.tools.jjq.mapper.JqType;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.SimpleTypeVisitor9;
import javax.lang.model.util.Types;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Accumulates minimal, condition-gated GraalVM Native Image reachability
 * metadata ({@code reachability-metadata.json}) for {@code @JqMapped} types
 * compiled by {@link JqMapperProcessor}.
 *
 * <p>Every entry carries {@code "condition": {"typeReached": ...}} so unused
 * model types in shared libraries never pull dead mappings or reflection
 * metadata into a native binary, while standalone (non-Quarkus)
 * {@code JqMapper.create()} apps work out of the box without manual
 * {@code reflect-config.json} files or {@code JqMappingRegistry} wiring.</p>
 */
final class ReachabilityMetadataGenerator {

    private static final String METADATA_ROOT = "META-INF/native-image/io.hyperfoil.tools/jjq-mapper-";
    private static final String METADATA_FILE = "reachability-metadata.json";
    /**
     * Runtime reachability condition for model/mapping/enum/polymorphic entries.
     *
     * <p>In GraalVM 25 ({@code --future-defaults=all}), {@code typeReached} is
     * checked at runtime: conditioning {@code Foo_JqMapping.<init>()} or
     * {@code MyEnum.values()} on {@code Foo}/{@code MyEnum} deadlocks on first
     * deserialization because {@code Foo.class} has not been instantiated or
     * initialized yet when {@code JqMapper.fromJson(json, Foo.class)} runs
     * (and interfaces like {@code @JqType} bases are never instantiated at all).
     * Conditioning on {@code JqMapper} guarantees the metadata activates before
     * any {@code fromJson}/{@code toJson} call while keeping libraries inert
     * in binaries that never use {@code JqMapper}.</p>
     */
    static final String MAPPER_CONDITION = "io.hyperfoil.tools.jjq.mapper.JqMapper";

    private static final Set<String> POLY_BASE_ANNOTATIONS = Set.of(
            JqType.class.getName(),
            JqKeys.class.getName(),
            "com.fasterxml.jackson.annotation.JsonTypeInfo",
            "jakarta.json.bind.annotation.JsonbTypeInfo");

    private static final Set<String> IDENTITY_ANNOTATIONS = Set.of(
            JqId.class.getName(),
            "com.fasterxml.jackson.annotation.JsonIdentityInfo");

    private static final Set<String> RUNTIME_CLASS_METADATA_ANNOTATIONS = Set.of(
            JqName.class.getName(),
            JqRootName.class.getName(),
            "com.fasterxml.jackson.annotation.JsonRootName");

    private static final Set<String> ENUM_VALUE_ANNOTATIONS = Set.of(
            "com.fasterxml.jackson.annotation.JsonValue");

    private static final Set<String> ENUM_CREATOR_ANNOTATIONS = Set.of(
            JqCreator.class.getName(),
            "com.fasterxml.jackson.annotation.JsonCreator",
            "jakarta.json.bind.annotation.JsonbCreator");

    private static final Set<String> ENUM_CONSTANT_ANNOTATIONS = Set.of(
            JqName.class.getName(),
            "com.fasterxml.jackson.annotation.JsonProperty",
            "com.fasterxml.jackson.annotation.JsonEnumDefaultValue");

    private record EntryKey(String type, String conditionTypeReached)
            implements Comparable<EntryKey> {
        @Override
        public int compareTo(EntryKey other) {
            int cmp = this.type.compareTo(other.type);
            if (cmp != 0) return cmp;
            return this.conditionTypeReached.compareTo(other.conditionTypeReached);
        }
    }

    private record MethodSig(String name, List<String> parameterTypes)
            implements Comparable<MethodSig> {
        @Override
        public int compareTo(MethodSig other) {
            int cmp = this.name.compareTo(other.name);
            if (cmp != 0) return cmp;
            int min = Math.min(this.parameterTypes.size(), other.parameterTypes.size());
            for (int i = 0; i < min; i++) {
                cmp = this.parameterTypes.get(i).compareTo(other.parameterTypes.get(i));
                if (cmp != 0) return cmp;
            }
            return Integer.compare(this.parameterTypes.size(), other.parameterTypes.size());
        }
    }

    private static final class ReflectionEntry {
        boolean allDeclaredConstructors;
        boolean allDeclaredMethods;
        boolean allDeclaredFields;
        final Set<MethodSig> methods = new TreeSet<>();
        final Set<String> fields = new TreeSet<>();
    }

    private final Map<EntryKey, ReflectionEntry> entries = new TreeMap<>();
    private final Set<String> seedTypes = new TreeSet<>();

    boolean isEmpty() {
        return entries.isEmpty();
    }

    private ReflectionEntry entry(String conditionTypeReached, String type) {
        Objects.requireNonNull(conditionTypeReached, "conditionTypeReached");
        Objects.requireNonNull(type, "type");
        return entries.computeIfAbsent(new EntryKey(type, conditionTypeReached), k -> new ReflectionEntry());
    }

    /**
     * Register a generated {@code *_JqMapping} no-arg constructor conditioned
     * on {@link #MAPPER_CONDITION} so {@code JqMapper.create().fromJson(..., Foo.class)}
     * discovers and instantiates the mapping on first use before {@code Foo} is
     * ever instantiated. Also registers class-level metadata for polymorphic
     * base ancestors.
     */
    void recordGeneratedMapping(String targetBinaryName, String mappingBinaryName,
            CollectionOfStrings polyAncestors) {
        seedTypes.add(targetBinaryName);
        MethodSig init = new MethodSig("<init>", List.of());
        entry(MAPPER_CONDITION, mappingBinaryName).methods.add(init);
        for (String ancestor : polyAncestors.values()) {
            entry(MAPPER_CONDITION, ancestor);
        }
    }

    record CollectionOfStrings(List<String> values) {}

    /** Register one private/cross-package POJO field read via {@code getDeclaredField}. */
    void recordPojoFieldHandle(String mappingBinaryName, String fieldOwnerBinaryName,
            String fieldName) {
        entry(mappingBinaryName, fieldOwnerBinaryName).fields.add(fieldName);
    }

    /** Register class-level metadata only (no methods, constructors, or fields). */
    void recordClassMetadataOnly(String conditionBinaryName, String targetBinaryName) {
        entry(conditionBinaryName, targetBinaryName);
    }

    /** Register full declared reflection metadata for a reflection-path type. */
    void recordFullReflection(String conditionBinaryName, String targetBinaryName) {
        seedTypes.add(targetBinaryName);
        ReflectionEntry e = entry(conditionBinaryName, targetBinaryName);
        e.allDeclaredConstructors = true;
        e.allDeclaredMethods = true;
        e.allDeclaredFields = true;
    }

    /** Register {@code values()} only for a plain unannotated enum. */
    void recordPlainEnum(String conditionBinaryName, String enumBinaryName) {
        entry(conditionBinaryName, enumBinaryName).methods.add(new MethodSig("values", List.of()));
    }

    /**
     * Resolve transitive referenced types (enums, polymorphic bases, nested
     * unmapped models, and runtime class annotations) across all processed
     * {@code @JqMapped} roots once every annotation-processing round has
     * populated {@code generatedTargets}.
     */
    void resolveReferencedTypes(List<TypeElement> generatedRoots,
            List<TypeElement> reflectionOnlyRoots,
            Set<String> generatedTargets,
            ProcessingEnvironment env) {
        Elements elements = env.getElementUtils();
        Types types = env.getTypeUtils();

        Queue<TypeWorkItem> worklist = new ArrayDeque<>();
        Set<String> visitedTargets = new LinkedHashSet<>();

        for (TypeElement root : generatedRoots) {
            String binaryName = elements.getBinaryName(root).toString();
            if (hasAnyAnnotation(root, IDENTITY_ANNOTATIONS)) {
                // Identity POJOs skip codegen completely; identity records use
                // IdGeneratedWrapper (which falls back on views and reads @JqId).
                recordFullReflection(MAPPER_CONDITION, binaryName);
            } else if (hasAnyAnnotation(root, RUNTIME_CLASS_METADATA_ANNOTATIONS)) {
                recordClassMetadataOnly(MAPPER_CONDITION, binaryName);
            }
            enqueuePolyAncestorsAndFields(root, MAPPER_CONDITION, false, worklist, elements, types);
        }

        for (TypeElement root : reflectionOnlyRoots) {
            String binaryName = elements.getBinaryName(root).toString();
            recordFullReflection(MAPPER_CONDITION, binaryName);
            visitedTargets.add(binaryName);
            enqueuePolyAncestorsAndFields(root, MAPPER_CONDITION, true, worklist, elements, types);
        }

        while (!worklist.isEmpty()) {
            TypeWorkItem item = worklist.remove();
            TypeElement type = item.type();
            String binaryName = elements.getBinaryName(type).toString();
            if (isExcluded(binaryName)) {
                continue;
            }
            String condition = MAPPER_CONDITION;

            if (type.getKind() == ElementKind.ENUM) {
                if (!visitedTargets.add(binaryName)) {
                    continue;
                }
                registerEnum(type, condition, binaryName, elements, types);
                continue;
            }

            boolean polyBase = hasAnyAnnotation(type, POLY_BASE_ANNOTATIONS);
            if (polyBase) {
                recordClassMetadataOnly(condition, binaryName);
                if (!visitedTargets.add(binaryName)) {
                    continue;
                }
                for (TypeElement sub : polymorphicSubtypesOf(type, types)) {
                    String subBinary = elements.getBinaryName(sub).toString();
                    if (!generatedTargets.contains(subBinary)) {
                        worklist.add(new TypeWorkItem(sub, condition));
                    }
                }
                continue;
            }

            if (generatedTargets.contains(binaryName)) {
                // Already handled by its own *_JqMapping (and recorded during process()).
                continue;
            }

            if (type.getKind() == ElementKind.INTERFACE
                    || type.getKind() == ElementKind.ANNOTATION_TYPE) {
                continue;
            }

            if (!visitedTargets.add(binaryName)) {
                continue;
            }

            // Unmapped concrete record or POJO referenced by a @JqMapped model
            // (or polymorphic base): falls back to reflective ClassMapping.
            recordFullReflection(condition, binaryName);
            enqueuePolyAncestorsAndFields(type, condition, true, worklist, elements, types);
        }
    }

    private record TypeWorkItem(TypeElement type, String conditionBinaryName) {}

    private void enqueuePolyAncestorsAndFields(TypeElement owner, String conditionBinaryName,
            boolean includeReflectiveAnnotationTargets,
            Queue<TypeWorkItem> worklist, Elements elements, Types types) {
        // Check polymorphic supertypes/interfaces
        for (TypeElement ancestor : superHierarchy(owner, types)) {
            if (hasAnyAnnotation(ancestor, POLY_BASE_ANNOTATIONS)) {
                worklist.add(new TypeWorkItem(ancestor, null));
            }
        }
        String memberCondition = includeReflectiveAnnotationTargets ? conditionBinaryName : null;
        // Walk record components or non-static fields
        if (owner.getKind() == ElementKind.RECORD) {
            for (RecordComponentElement rc : owner.getRecordComponents()) {
                if (isSkippedMember(rc, includeReflectiveAnnotationTargets)) continue;
                collectTypes(rc.asType(), memberCondition, worklist, types);
                if (includeReflectiveAnnotationTargets) {
                    enqueueAnnotationTargets(rc, conditionBinaryName, worklist, types);
                }
            }
        } else {
            for (TypeElement level = owner; level != null; level = superclassElement(level, types)) {
                if (isExcluded(elements.getBinaryName(level).toString())) break;
                for (Element enclosed : level.getEnclosedElements()) {
                    if (enclosed.getKind() == ElementKind.FIELD) {
                        VariableElement field = (VariableElement) enclosed;
                        if (field.getModifiers().contains(Modifier.STATIC)
                                || field.getModifiers().contains(Modifier.TRANSIENT)
                                || field.getSimpleName().toString().startsWith("this$")) {
                            continue;
                        }
                        if (isSkippedMember(field, includeReflectiveAnnotationTargets)) continue;
                        collectTypes(field.asType(), memberCondition, worklist, types);
                        if (includeReflectiveAnnotationTargets) {
                            enqueueAnnotationTargets(field, conditionBinaryName, worklist, types);
                        }
                    } else if (enclosed.getKind() == ElementKind.METHOD
                            && includeReflectiveAnnotationTargets) {
                        ExecutableElement method = (ExecutableElement) enclosed;
                        if (method.getModifiers().contains(Modifier.STATIC)) {
                            if (hasAnyAnnotation(method, ENUM_CREATOR_ANNOTATIONS)) {
                                for (VariableElement p : method.getParameters()) {
                                    collectTypes(p.asType(), memberCondition, worklist, types);
                                }
                            }
                            continue;
                        }
                        if (method.getParameters().isEmpty()
                                && method.getReturnType().getKind() != TypeKind.VOID) {
                            collectTypes(method.getReturnType(), memberCondition, worklist, types);
                        } else if (method.getParameters().size() == 1) {
                            collectTypes(method.getParameters().get(0).asType(), memberCondition, worklist, types);
                        }
                        enqueueAnnotationTargets(method, conditionBinaryName, worklist, types);
                    }
                }
            }
        }
        if (includeReflectiveAnnotationTargets) {
            enqueueAnnotationTargets(owner, conditionBinaryName, worklist, types);
        }
    }

    private void enqueueAnnotationTargets(Element element, String conditionBinaryName,
            Queue<TypeWorkItem> worklist, Types types) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String ann = mirror.getAnnotationType().toString();
            if (ann.equals(JqBuilder.class.getName())
                    || ann.equals(JqConverter.class.getName())
                    || ann.equals("jakarta.json.bind.annotation.JsonbTypeAdapter")
                    || ann.equals("jakarta.json.bind.annotation.JsonbVisibility")
                    || ann.equals("jakarta.json.bind.annotation.JsonbTypeSerializer")
                    || ann.equals("jakarta.json.bind.annotation.JsonbTypeDeserializer")) {
                TypeElement target = annotationClassValue(mirror, "value", types);
                if (target != null) {
                    worklist.add(new TypeWorkItem(target, conditionBinaryName));
                }
            } else if (ann.endsWith(".JsonDeserialize")) {
                TypeElement builder = annotationClassValue(mirror, "builder", types);
                if (builder != null) {
                    worklist.add(new TypeWorkItem(builder, conditionBinaryName));
                }
            } else if (ann.equals(JqAdapter.class.getName())) {
                if (element instanceof VariableElement v) {
                    collectTypes(v.asType(), conditionBinaryName, worklist, types);
                } else if (element instanceof RecordComponentElement rc) {
                    collectTypes(rc.asType(), conditionBinaryName, worklist, types);
                } else if (element instanceof ExecutableElement m
                        && m.getParameters().isEmpty()
                        && m.getReturnType().getKind() != TypeKind.VOID) {
                    collectTypes(m.getReturnType(), conditionBinaryName, worklist, types);
                }
            }
        }
    }

    private boolean isSkippedMember(Element member, boolean reflectionOnlyOwner) {
        if (member.getAnnotation(JqIgnore.class) != null) return true;
        if (!reflectionOnlyOwner) {
            // Generated mappings invoke @JqConverter and @JqAdapter directly
            // without reflection on the member's declared type.
            if (member.getAnnotation(JqConverter.class) != null
                    || member.getAnnotation(JqAdapter.class) != null) {
                return true;
            }
        }
        return false;
    }

    private void registerEnum(TypeElement enumType, String condition, String binaryName,
            Elements elements, Types types) {
        boolean hasJqEnum = enumType.getAnnotation(JqEnum.class) != null;
        boolean hasAnnotatedConstant = false;
        boolean hasValueAccessor = false;
        boolean hasCreator = false;
        boolean hasCreatorCtor = false;

        List<String> constantFields = new ArrayList<>();
        List<MethodSig> handlerMethods = new ArrayList<>();

        for (Element enclosed : enumType.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.ENUM_CONSTANT) {
                if (hasAnyAnnotation(enclosed, ENUM_CONSTANT_ANNOTATIONS)) {
                    hasAnnotatedConstant = true;
                    constantFields.add(enclosed.getSimpleName().toString());
                }
            } else if (enclosed.getKind() == ElementKind.METHOD) {
                ExecutableElement method = (ExecutableElement) enclosed;
                boolean isValue = hasAnyAnnotation(method, ENUM_VALUE_ANNOTATIONS);
                boolean isCreator = hasAnyAnnotation(method, ENUM_CREATOR_ANNOTATIONS);
                if (isValue) hasValueAccessor = true;
                if (isCreator) hasCreator = true;
                if (isValue || isCreator) {
                    handlerMethods.add(methodSignature(method, elements, types));
                }
            } else if (enclosed.getKind() == ElementKind.CONSTRUCTOR) {
                if (hasAnyAnnotation(enclosed, ENUM_CREATOR_ANNOTATIONS)) {
                    hasCreator = true;
                    hasCreatorCtor = true;
                }
            }
        }

        if (!hasJqEnum && !hasAnnotatedConstant && !hasValueAccessor && !hasCreator) {
            recordPlainEnum(condition, binaryName);
            return;
        }

        ReflectionEntry e = entry(condition, binaryName);
        // values() is needed for Enum.valueOf / getEnumConstants unless a
        // creator owns deserialization and no constant renames or @JqEnum exist.
        if (hasJqEnum || hasAnnotatedConstant || (hasValueAccessor && !hasCreator)) {
            e.methods.add(new MethodSig("values", List.of()));
        }
        e.fields.addAll(constantFields);
        e.methods.addAll(handlerMethods);
        if (hasCreatorCtor) {
            e.allDeclaredConstructors = true;
        }
    }

    private MethodSig methodSignature(ExecutableElement method, Elements elements, Types types) {
        List<String> params = new ArrayList<>(method.getParameters().size());
        for (VariableElement param : method.getParameters()) {
            params.add(erasedReflectionTypeName(param.asType(), elements, types));
        }
        return new MethodSig(method.getSimpleName().toString(), params);
    }

    /**
     * Erased Java type name matching GraalVM {@code reachability-metadata.json}
     * {@code parameterTypes} syntax (primitives, {@code $}-separated binary
     * names, and {@code []} array suffixes).
     */
    static String erasedReflectionTypeName(TypeMirror mirror, Elements elements, Types types) {
        TypeMirror erased = types.erasure(mirror);
        return erased.accept(new SimpleTypeVisitor9<String, Void>() {
            @Override
            public String visitDeclared(DeclaredType t, Void unused) {
                Element el = t.asElement();
                if (el instanceof TypeElement te) {
                    return elements.getBinaryName(te).toString();
                }
                return t.toString();
            }

            @Override
            public String visitArray(ArrayType t, Void unused) {
                return t.getComponentType().accept(this, null) + "[]";
            }

            @Override
            public String visitPrimitive(PrimitiveType t, Void unused) {
                return switch (t.getKind()) {
                    case BOOLEAN -> "boolean";
                    case BYTE -> "byte";
                    case SHORT -> "short";
                    case INT -> "int";
                    case LONG -> "long";
                    case CHAR -> "char";
                    case FLOAT -> "float";
                    case DOUBLE -> "double";
                    default -> t.toString();
                };
            }

            @Override
            protected String defaultAction(TypeMirror t, Void unused) {
                return t.toString();
            }
        }, null);
    }

    private void collectTypes(TypeMirror mirror, String condition,
            Queue<TypeWorkItem> worklist, Types types) {
        if (mirror == null) return;
        mirror.accept(new SimpleTypeVisitor9<Void, Void>() {
            @Override
            public Void visitDeclared(DeclaredType t, Void unused) {
                Element el = t.asElement();
                if (el instanceof TypeElement te) {
                    worklist.add(new TypeWorkItem(te, condition));
                }
                for (TypeMirror arg : t.getTypeArguments()) {
                    arg.accept(this, null);
                }
                return null;
            }

            @Override
            public Void visitArray(ArrayType t, Void unused) {
                t.getComponentType().accept(this, null);
                return null;
            }

            @Override
            public Void visitWildcard(WildcardType t, Void unused) {
                if (t.getExtendsBound() != null) t.getExtendsBound().accept(this, null);
                if (t.getSuperBound() != null) t.getSuperBound().accept(this, null);
                return null;
            }

            @Override
            public Void visitTypeVariable(TypeVariable t, Void unused) {
                if (t.getUpperBound() != null) t.getUpperBound().accept(this, null);
                return null;
            }
        }, null);
    }

    /** Direct and transitive polymorphic base ancestors of {@code type}. */
    static List<String> polymorphicAncestorBinaryNames(TypeElement type,
            Elements elements, Types types) {
        List<String> result = new ArrayList<>();
        for (TypeElement ancestor : superHierarchy(type, types)) {
            if (hasAnyAnnotation(ancestor, POLY_BASE_ANNOTATIONS)) {
                result.add(elements.getBinaryName(ancestor).toString());
            }
        }
        return result;
    }

    private static List<TypeElement> superHierarchy(TypeElement type, Types types) {
        Set<TypeElement> visited = new LinkedHashSet<>();
        Queue<TypeElement> queue = new ArrayDeque<>();
        TypeElement superEl = superclassElement(type, types);
        if (superEl != null) queue.add(superEl);
        for (TypeMirror iface : type.getInterfaces()) {
            if (types.asElement(iface) instanceof TypeElement te) queue.add(te);
        }
        while (!queue.isEmpty()) {
            TypeElement current = queue.remove();
            if (!visited.add(current)) continue;
            TypeElement nextSuper = superclassElement(current, types);
            if (nextSuper != null) queue.add(nextSuper);
            for (TypeMirror iface : current.getInterfaces()) {
                if (types.asElement(iface) instanceof TypeElement te) queue.add(te);
            }
        }
        return new ArrayList<>(visited);
    }

    private static TypeElement superclassElement(TypeElement type, Types types) {
        TypeMirror sup = type.getSuperclass();
        if (sup == null || sup.getKind() != TypeKind.DECLARED) return null;
        Element el = types.asElement(sup);
        if (el instanceof TypeElement te && !"java.lang.Object".equals(te.getQualifiedName().toString())) {
            return te;
        }
        return null;
    }

    private static List<TypeElement> polymorphicSubtypesOf(TypeElement base, Types types) {
        Set<TypeElement> subs = new LinkedHashSet<>();
        for (TypeMirror permitted : base.getPermittedSubclasses()) {
            if (types.asElement(permitted) instanceof TypeElement te) {
                subs.add(te);
            }
        }
        for (AnnotationMirror mirror : base.getAnnotationMirrors()) {
            String ann = mirror.getAnnotationType().toString();
            if (ann.equals(JqType.class.getName())) {
                collectNestedAnnotationClasses(mirror, "mappings", "type", subs, types);
            } else if (ann.equals(JqKeys.class.getName())) {
                collectNestedAnnotationClasses(mirror, "value", "type", subs, types);
                TypeElement def = annotationClassValue(mirror, "defaultSubtype", types);
                if (def != null && !"java.lang.Void".equals(def.getQualifiedName().toString())) {
                    subs.add(def);
                }
            } else if (ann.equals("com.fasterxml.jackson.annotation.JsonSubTypes")) {
                collectNestedAnnotationClasses(mirror, "value", "value", subs, types);
            } else if (ann.equals("jakarta.json.bind.annotation.JsonbTypeInfo")) {
                collectNestedAnnotationClasses(mirror, "value", "type", subs, types);
            }
        }
        return new ArrayList<>(subs);
    }

    private static void collectNestedAnnotationClasses(AnnotationMirror parent,
            String arrayMember, String classMember, Set<TypeElement> out, Types types) {
        AnnotationValue arrayVal = memberValue(parent, arrayMember);
        if (arrayVal == null || !(arrayVal.getValue() instanceof List<?> list)) return;
        for (Object item : list) {
            if (item instanceof AnnotationValue av
                    && av.getValue() instanceof AnnotationMirror nested) {
                TypeElement te = annotationClassValue(nested, classMember, types);
                if (te != null) out.add(te);
            }
        }
    }

    private static TypeElement annotationClassValue(AnnotationMirror mirror,
            String memberName, Types types) {
        AnnotationValue val = memberValue(mirror, memberName);
        if (val == null || !(val.getValue() instanceof TypeMirror tm)) return null;
        Element el = types.asElement(tm);
        return el instanceof TypeElement te ? te : null;
    }

    private static AnnotationValue memberValue(AnnotationMirror mirror, String memberName) {
        for (var entry : mirror.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(memberName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean hasAnyAnnotation(Element element, Set<String> names) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (names.contains(mirror.getAnnotationType().toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcluded(String binaryName) {
        return binaryName.startsWith("java.")
                || binaryName.startsWith("javax.")
                || binaryName.startsWith("jdk.")
                || binaryName.startsWith("sun.")
                || binaryName.startsWith("jakarta.")
                || binaryName.startsWith("io.hyperfoil.tools.jjq.value.");
    }

    /**
     * Compute a deterministic, collision-free resource path under
     * {@code META-INF/native-image/io.hyperfoil.tools/jjq-mapper/} so multiple
     * modules in the same fat/uber JAR never overwrite each other's metadata.
     */
    String defaultResourcePath() {
        List<String> keys = new ArrayList<>();
        if (!seedTypes.isEmpty()) {
            keys.addAll(seedTypes);
        } else {
            for (EntryKey key : entries.keySet()) {
                keys.add(key.type());
            }
            keys.sort(Comparator.naturalOrder());
        }
        String prefix = commonPackagePrefix(keys);
        String hash = shortHash(keys);
        String slug = prefix.isEmpty() ? "root-" + hash : prefix + "-" + hash;
        return METADATA_ROOT + slug + "/" + METADATA_FILE;
    }

    private static String commonPackagePrefix(List<String> binaryNames) {
        String common = null;
        for (String name : binaryNames) {
            int dot = name.lastIndexOf('.');
            String pkg = dot < 0 ? "" : name.substring(0, dot);
            if (common == null) {
                common = pkg;
            } else {
                common = sharedDotPrefix(common, pkg);
            }
            if (common.isEmpty()) break;
        }
        if (common == null || common.isEmpty()) return "";
        // Sanitize any unexpected characters for safe path segment usage
        StringBuilder sb = new StringBuilder(common.length());
        for (int i = 0; i < common.length(); i++) {
            char c = common.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sharedDotPrefix(String a, String b) {
        if (a.equals(b)) return a;
        int min = Math.min(a.length(), b.length());
        int lastDot = -1;
        for (int i = 0; i < min; i++) {
            char ca = a.charAt(i);
            if (ca != b.charAt(i)) break;
            if (ca == '.') lastDot = i;
        }
        if (a.length() > b.length() && a.charAt(b.length()) == '.' && a.startsWith(b)) {
            return b;
        }
        if (b.length() > a.length() && b.charAt(a.length()) == '.' && b.startsWith(a)) {
            return a;
        }
        return lastDot < 0 ? "" : a.substring(0, lastDot);
    }

    private static String shortHash(List<String> keys) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String key : keys) {
                md.update(key.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                int v = digest[i] & 0xFF;
                hex.append(Character.forDigit(v >>> 4, 16));
                hex.append(Character.forDigit(v & 0x0F, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 unavailable", e);
        }
    }

    /** Render deterministic GraalVM Reachability Metadata v1 JSON. */
    String toJson() {
        StringBuilder sb = new StringBuilder(Math.max(256, entries.size() * 140));
        sb.append("{\n");
        sb.append("  \"reflection\": [\n");
        int idx = 0;
        int total = entries.size();
        for (var mapEntry : entries.entrySet()) {
            EntryKey key = mapEntry.getKey();
            ReflectionEntry e = mapEntry.getValue();
            sb.append("    {\n");
            sb.append("      \"condition\": {\n");
            sb.append("        \"typeReached\": ");
            appendJsonString(sb, key.conditionTypeReached());
            sb.append("\n      },\n");
            sb.append("      \"type\": ");
            appendJsonString(sb, key.type());

            if (e.allDeclaredConstructors) {
                sb.append(",\n      \"allDeclaredConstructors\": true");
            }
            if (e.allDeclaredMethods) {
                sb.append(",\n      \"allDeclaredMethods\": true");
            }
            if (e.allDeclaredFields) {
                sb.append(",\n      \"allDeclaredFields\": true");
            }

            List<MethodSig> filteredMethods = new ArrayList<>();
            for (MethodSig m : e.methods) {
                boolean isCtor = "<init>".equals(m.name());
                if (isCtor && e.allDeclaredConstructors) continue;
                if (!isCtor && e.allDeclaredMethods) continue;
                filteredMethods.add(m);
            }
            if (!filteredMethods.isEmpty()) {
                sb.append(",\n      \"methods\": [\n");
                for (int i = 0; i < filteredMethods.size(); i++) {
                    MethodSig m = filteredMethods.get(i);
                    sb.append("        {\n");
                    sb.append("          \"name\": ");
                    appendJsonString(sb, m.name());
                    sb.append(",\n          \"parameterTypes\": [");
                    for (int p = 0; p < m.parameterTypes().size(); p++) {
                        if (p > 0) sb.append(", ");
                        appendJsonString(sb, m.parameterTypes().get(p));
                    }
                    sb.append("]\n        }");
                    if (i + 1 < filteredMethods.size()) sb.append(',');
                    sb.append('\n');
                }
                sb.append("      ]");
            }

            if (!e.allDeclaredFields && !e.fields.isEmpty()) {
                sb.append(",\n      \"fields\": [\n");
                int fi = 0;
                for (String field : e.fields) {
                    sb.append("        {\n          \"name\": ");
                    appendJsonString(sb, field);
                    sb.append("\n        }");
                    if (++fi < e.fields.size()) sb.append(',');
                    sb.append('\n');
                }
                sb.append("      ]");
            }

            sb.append("\n    }");
            if (++idx < total) sb.append(',');
            sb.append('\n');
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
