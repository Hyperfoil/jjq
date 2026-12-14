package io.hyperfoil.tools.jjq.quarkus.deployment;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;

import org.jboss.jandex.AnnotationInstance;
import org.jboss.jandex.AnnotationTarget;
import org.jboss.jandex.AnnotationValue;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.DotName;
import org.jboss.jandex.FieldInfo;
import org.jboss.jandex.IndexView;
import org.jboss.jandex.MethodInfo;
import org.jboss.jandex.MethodParameterInfo;
import org.jboss.jandex.ParameterizedType;
import org.jboss.jandex.Type;

/**
 * Pure-Jandex discovery of REST JSON model types when REST replacement mode
 * is enabled (the default unless another JSON REST engine is present;
 * issues #266, #282).
 *
 * <p>Scans both server resources and REST client interfaces without
 * classloading: server request bodies and client response bodies feed
 * build-time {@code DirectReader} generation (including {@code List<T>} and
 * {@code T[]} wrappers), and the transitive closure over fields, getters,
 * setters, creators, typed any-setters, sealed permits, and subtype
 * annotations feeds native-image reflection registration.</p>
 */
public final class RestModelDiscovery {

    public record Result(
            Set<String> readBodyTypes,
            Set<String> readListElementTypes,
            Set<String> readArrayElementTypes,
            Set<String> allModelTypes) {
    }

    /** No discovered models — served to consumers when rest-replacement is off. */
    public static final Result EMPTY =
            new Result(Set.of(), Set.of(), Set.of(), Set.of());

    private static final DotName JAX_CONSUMES = DotName.createSimple("jakarta.ws.rs.Consumes");
    private static final DotName JAX_PRODUCES = DotName.createSimple("jakarta.ws.rs.Produces");
    private static final DotName REST_STREAM_ELEMENT_TYPE = DotName.createSimple(
            "org.jboss.resteasy.reactive.RestStreamElementType");
    private static final DotName REST_FORM =
            DotName.createSimple("org.jboss.resteasy.reactive.RestForm");
    private static final DotName PART_TYPE =
            DotName.createSimple("org.jboss.resteasy.reactive.PartType");
    private static final DotName BEAN_PARAM = DotName.createSimple("jakarta.ws.rs.BeanParam");
    private static final DotName JAVA_OBJECT = DotName.createSimple("java.lang.Object");
    private static final DotName REGISTER_REST_CLIENT =
            DotName.createSimple("org.eclipse.microprofile.rest.client.inject.RegisterRestClient");
    private static final DotName JAVA_LIST = DotName.createSimple(java.util.List.class.getName());

    private static final DotName JSON_SUB_TYPES =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonSubTypes");
    private static final DotName JSONB_TYPE_INFO =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbTypeInfo");
    private static final DotName JSON_ANY_SETTER =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonAnySetter");
    private static final DotName JQ_ANY_SETTER =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqAnySetter");
    private static final DotName JSON_CREATOR =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonCreator");
    private static final DotName JQ_CREATOR =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqCreator");
    private static final DotName JSONB_CREATOR =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbCreator");
    private static final DotName JQ_TYPE =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqType");
    private static final DotName JQ_KEYS =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqKeys");

    private static final List<DotName> HTTP_METHODS = List.of(
            DotName.createSimple("jakarta.ws.rs.GET"),
            DotName.createSimple("jakarta.ws.rs.POST"),
            DotName.createSimple("jakarta.ws.rs.PUT"),
            DotName.createSimple("jakarta.ws.rs.PATCH"),
            DotName.createSimple("jakarta.ws.rs.DELETE"));

    private static final Set<DotName> BODY_HTTP_METHODS = Set.of(
            DotName.createSimple("jakarta.ws.rs.POST"),
            DotName.createSimple("jakarta.ws.rs.PUT"),
            DotName.createSimple("jakarta.ws.rs.PATCH"),
            DotName.createSimple("jakarta.ws.rs.DELETE"));

    private static final List<DotName> BINDING_ANNOTATIONS = List.of(
            DotName.createSimple("jakarta.ws.rs.QueryParam"),
            DotName.createSimple("jakarta.ws.rs.PathParam"),
            DotName.createSimple("jakarta.ws.rs.HeaderParam"),
            DotName.createSimple("jakarta.ws.rs.CookieParam"),
            DotName.createSimple("jakarta.ws.rs.FormParam"),
            DotName.createSimple("jakarta.ws.rs.MatrixParam"),
            DotName.createSimple("jakarta.ws.rs.BeanParam"),
            DotName.createSimple("jakarta.ws.rs.core.Context"),
            DotName.createSimple("jakarta.ws.rs.container.Suspended"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestPath"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestQuery"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestHeader"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestCookie"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestForm"),
            DotName.createSimple("org.jboss.resteasy.reactive.RestMatrix"));

    private static final Set<String> SINGLE_ARG_WRAPPERS = Set.of(
            "io.smallrye.mutiny.Uni",
            "io.smallrye.mutiny.Multi",
            "java.util.concurrent.CompletionStage",
            "java.util.concurrent.CompletableFuture",
            "org.jboss.resteasy.reactive.RestResponse");

    private RestModelDiscovery() {}

    static Result discover(IndexView index) {
        return discover(index, Thread.currentThread().getContextClassLoader());
    }

    static Result discover(IndexView index, ClassLoader loader) {
        Set<String> readBodies = new LinkedHashSet<>();
        Set<String> readLists = new LinkedHashSet<>();
        Set<String> readArrays = new LinkedHashSet<>();
        Queue<DotName> worklist = new ArrayDeque<>();

        for (DotName httpMethod : HTTP_METHODS) {
            boolean acceptsBody = BODY_HTTP_METHODS.contains(httpMethod);
            for (AnnotationInstance ann : index.getAnnotations(httpMethod)) {
                if (ann.target().kind() != AnnotationTarget.Kind.METHOD) continue;
                MethodInfo method = ann.target().asMethod();
                ClassInfo owner = method.declaringClass();
                boolean isClient = isRestClient(index, owner);

                // Multipart JSON parts are not the method's entity, so they
                // are invisible to the JSON media-type branch below. Collect
                // them independently: @RestForm parameters (and @RestForm
                // fields inside @BeanParam beans) still use the mapper. On a
                // client they are outbound, so only servers get read targets.
                collectMultipartParts(index, method, !isClient, worklist,
                        readBodies, readLists, readArrays);

                if (acceptsBody && isJsonMedia(method, owner, JAX_CONSUMES)) {
                    List<Type> entities = new ArrayList<>();
                    for (MethodParameterInfo param : method.parameters()) {
                        if (!isBoundParameter(param)) {
                            entities.add(param.type());
                        }
                    }
                    if (entities.size() == 1) {
                        Type entity = entities.get(0);
                        collectReferencedClasses(entity, worklist);
                        if (!isClient) {
                            recordReadTarget(index, entity, readBodies, readLists, readArrays);
                        }
                    }
                }

                Type ret = method.returnType();
                if (ret.kind() != Type.Kind.VOID && ret.kind() != Type.Kind.PRIMITIVE
                        && isJsonMedia(method, owner, JAX_PRODUCES)) {
                    Type unwrapped = unwrapResponseType(ret);
                    collectReferencedClasses(unwrapped, worklist);
                    if (isClient) {
                        recordReadTarget(index, unwrapped, readBodies, readLists, readArrays);
                    }
                }
            }
        }

        Set<String> allModels = expandTransitiveClosure(index, worklist, loader);
        return new Result(readBodies, readLists, readArrays, allModels);
    }

    /**
     * A REST client is an interface annotated with {@code @RegisterRestClient}
     * or an interface with no indexed implementation (programmatic clients
     * built through {@code RestClientBuilder} do not need the annotation).
     * A JAX-RS resource interface is implemented by a concrete resource
     * class and must keep server-direction body discovery (issue #287).
     */
    static boolean isRestClient(IndexView index, ClassInfo owner) {
        if (owner.declaredAnnotation(REGISTER_REST_CLIENT) != null) {
            return true;
        }
        if (!owner.isInterface()) {
            return false;
        }
        return index.getAllKnownImplementors(owner.name()).isEmpty();
    }

    private static void collectMultipartParts(IndexView index, MethodInfo method,
            boolean serverSide, Queue<DotName> worklist, Set<String> readBodies,
            Set<String> readLists, Set<String> readArrays) {
        for (MethodParameterInfo param : method.parameters()) {
            if (param.annotation(REST_FORM) != null) {
                collectFormPart(index, param.type(), serverSide && isJsonPart(param), worklist,
                        readBodies, readLists, readArrays);
            } else if (param.annotation(BEAN_PARAM) != null) {
                collectBeanParamParts(index, param.type(), serverSide, worklist,
                        readBodies, readLists, readArrays, new LinkedHashSet<>());
            }
        }
    }

    private static void collectBeanParamParts(IndexView index, Type beanType,
            boolean serverSide, Queue<DotName> worklist, Set<String> readBodies,
            Set<String> readLists, Set<String> readArrays, Set<DotName> seenBeans) {
        if (beanType == null || beanType.kind() != Type.Kind.CLASS) {
            return;
        }
        DotName beanName = beanType.asClassType().name();
        if (!seenBeans.add(beanName)) {
            return;
        }
        ClassInfo bean = index.getClassByName(beanName);
        if (bean == null) {
            collectReferencedClasses(beanType, worklist);
            return;
        }
        collectBeanParamMembers(index, bean, serverSide, worklist,
                readBodies, readLists, readArrays, seenBeans);
    }

    /**
     * Fields, methods, and constructor parameters of a bean param,
     * including members inherited from indexed superclasses. Parameter
     * annotations cover setter-style carriers
     * ({@code void setValue(@RestForm T)}); method-level annotations are
     * also honored defensively for bytecode that carries them, even though
     * {@code @RestForm}/{@code @BeanParam} target only fields and parameters
     * in Java source.
     */
    private static void collectBeanParamMembers(IndexView index, ClassInfo bean,
            boolean serverSide, Queue<DotName> worklist, Set<String> readBodies,
            Set<String> readLists, Set<String> readArrays, Set<DotName> seenBeans) {
        for (FieldInfo field : bean.fields()) {
            if (field.hasAnnotation(REST_FORM)) {
                collectFormPart(index, field.type(), serverSide && isJsonPart(field), worklist,
                        readBodies, readLists, readArrays);
            } else if (field.hasAnnotation(BEAN_PARAM)) {
                collectBeanParamParts(index, field.type(), serverSide, worklist,
                        readBodies, readLists, readArrays, seenBeans);
            }
        }
        for (MethodInfo method : bean.methods()) {
            if (method.isSynthetic() || method.isBridge()) {
                continue;
            }
            boolean jsonPart = isJsonPart(method);
            if (method.hasAnnotation(REST_FORM)) {
                if (method.parametersCount() == 1) {
                    collectFormPart(index, method.parameterType(0),
                            serverSide && jsonPart, worklist,
                            readBodies, readLists, readArrays);
                } else if (method.parametersCount() == 0
                        && method.returnType().kind() != Type.Kind.VOID) {
                    collectFormPart(index, method.returnType(),
                            serverSide && jsonPart, worklist,
                            readBodies, readLists, readArrays);
                }
            } else if (method.hasAnnotation(BEAN_PARAM)) {
                if (method.parametersCount() == 1) {
                    collectBeanParamParts(index, method.parameterType(0), serverSide,
                            worklist, readBodies, readLists, readArrays, seenBeans);
                } else if (method.parametersCount() == 0) {
                    collectBeanParamParts(index, method.returnType(), serverSide,
                            worklist, readBodies, readLists, readArrays, seenBeans);
                }
            }
            for (MethodParameterInfo param : method.parameters()) {
                if (param.annotation(REST_FORM) != null) {
                    collectFormPart(index, param.type(),
                            serverSide && isJsonPart(param), worklist,
                            readBodies, readLists, readArrays);
                } else if (param.annotation(BEAN_PARAM) != null) {
                    collectBeanParamParts(index, param.type(), serverSide, worklist,
                            readBodies, readLists, readArrays, seenBeans);
                }
            }
        }
        DotName superName = bean.superName();
        if (superName != null && !JAVA_OBJECT.equals(superName)) {
            ClassInfo superBean = index.getClassByName(superName);
            if (superBean != null) {
                collectBeanParamMembers(index, superBean, serverSide, worklist,
                        readBodies, readLists, readArrays, seenBeans);
            }
        }
    }

    private static boolean isJsonPart(FieldInfo field) {
        return isJsonPart(field.annotation(PART_TYPE));
    }

    private static boolean isJsonPart(MethodInfo method) {
        return isJsonPart(method.annotation(PART_TYPE));
    }

    private static boolean isJsonPart(MethodParameterInfo param) {
        return isJsonPart(param.annotation(PART_TYPE));
    }

    /**
     * A multipart part without {@code @PartType} is assumed JSON; an
     * explicit non-JSON media type means jjq neither reads nor claims it.
     */
    private static boolean isJsonPart(AnnotationInstance partType) {
        if (partType == null) {
            return true;
        }
        AnnotationValue value = partType.value();
        if (value == null || value.kind() != AnnotationValue.Kind.STRING) {
            return true;
        }
        return isJsonMediaType(value.asString());
    }

    private static void collectFormPart(IndexView index, Type type, boolean readTarget,
            Queue<DotName> worklist, Set<String> readBodies, Set<String> readLists,
            Set<String> readArrays) {
        collectReferencedClasses(type, worklist);
        if (readTarget) {
            recordReadTarget(index, type, readBodies, readLists, readArrays);
        }
    }

    /**
     * Whether a class name belongs to JDK, JAX-RS, Vert.x, JSON-P, or jjq's
     * own {@code JqValue} tree and must be excluded from REST model discovery
     * and replacement claiming.
     */
    static boolean isExcludedName(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("jakarta.ws.rs.")
                || className.startsWith("jakarta.json.")
                || className.startsWith("jakarta.servlet.")
                || className.startsWith("jakarta.activation.")
                || className.startsWith("io.vertx.core.json.")
                || className.startsWith("io.vertx.core.buffer.")
                || className.startsWith("io.netty.buffer.")
                || className.startsWith("io.smallrye.mutiny.")
                || className.startsWith("org.jboss.resteasy.reactive.")
                || className.startsWith("io.hyperfoil.tools.jjq.value.")
                || className.equals("io.quarkiverse.httpproblem.HttpProblem");
    }

    private static void recordReadTarget(IndexView index, Type type,
            Set<String> readBodies, Set<String> readLists, Set<String> readArrays) {
        if (type.kind() == Type.Kind.CLASS) {
            DotName name = type.asClassType().name();
            if (isCandidateDirectReader(index, name)) {
                readBodies.add(name.toString());
            }
            return;
        }
        if (type.kind() == Type.Kind.PARAMETERIZED_TYPE) {
            ParameterizedType pt = type.asParameterizedType();
            if (JAVA_LIST.equals(pt.name()) && pt.arguments().size() == 1
                    && pt.arguments().get(0).kind() == Type.Kind.CLASS) {
                DotName elem = pt.arguments().get(0).asClassType().name();
                if (isCandidateDirectReader(index, elem)) {
                    readLists.add(elem.toString());
                    readBodies.add(elem.toString());
                }
            }
            return;
        }
        if (type.kind() == Type.Kind.ARRAY && type.asArrayType().dimensions() == 1) {
            Type component = type.asArrayType().component();
            if (component.kind() == Type.Kind.CLASS) {
                DotName elem = component.asClassType().name();
                if (isCandidateDirectReader(index, elem)) {
                    readArrays.add(elem.toString());
                    readBodies.add(elem.toString());
                }
            }
        }
    }

    private static boolean isCandidateDirectReader(IndexView index, DotName name) {
        if (isExcludedName(name.toString())) {
            return false;
        }
        ClassInfo info = index.getClassByName(name);
        if (info == null) {
            return true;
        }
        return !info.isInterface() && !info.isEnum() && !info.isAnnotation()
                && !Modifier.isAbstract(info.flags());
    }

    /**
     * Expand the transitive reflection closure for the supplied roots
     * (mapped types, polymorphic families, builder/converter classes).
     * Unindexed roots and nested types are resolved through the deployment
     * classloader so classes from external JARs do not stop traversal
     * (issue #287).
     */
    static Set<String> expand(IndexView index, Collection<DotName> roots, ClassLoader loader) {
        Queue<DotName> worklist = new ArrayDeque<>(roots);
        return expandTransitiveClosure(index, worklist, loader);
    }

    /**
     * Expand the closure for roots supplied as Jandex types, used by the
     * Hibernate {@code @JdbcTypeCode(SqlTypes.JSON)} field scan.
     */
    static Set<String> expandTypes(IndexView index, Collection<Type> roots, ClassLoader loader) {
        Queue<DotName> worklist = new ArrayDeque<>();
        for (Type root : roots) {
            collectReferencedClasses(root, worklist);
        }
        return expandTransitiveClosure(index, worklist, loader);
    }

    private static Set<String> expandTransitiveClosure(IndexView index, Queue<DotName> worklist,
            ClassLoader loader) {
        Set<DotName> visited = new LinkedHashSet<>();
        Set<String> models = new LinkedHashSet<>();
        while (!worklist.isEmpty()) {
            DotName name = worklist.remove();
            if (name == null || isExcludedName(name.toString()) || !visited.add(name)) {
                continue;
            }
            models.add(name.toString());
            ClassInfo info = index.getClassByName(name);
            if (info == null) {
                expandExternalClass(name, loader, worklist);
                continue;
            }
            DotName superName = info.superName();
            if (superName != null && !isExcludedName(superName.toString())) {
                worklist.add(superName);
            }
            for (FieldInfo field : info.fields()) {
                if (!Modifier.isStatic(field.flags())) {
                    collectReferencedClasses(field.type(), worklist);
                }
            }
            for (MethodInfo method : info.methods()) {
                if (method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                if (method.name().equals("<clinit>")) {
                    continue;
                }
                if (method.name().equals("<init>")
                        || method.hasDeclaredAnnotation(JSON_CREATOR)
                        || method.hasDeclaredAnnotation(JQ_CREATOR)
                        || method.hasDeclaredAnnotation(JSONB_CREATOR)) {
                    for (Type paramType : method.parameterTypes()) {
                        collectReferencedClasses(paramType, worklist);
                    }
                    continue;
                }
                if (Modifier.isStatic(method.flags())) {
                    continue;
                }
                int paramCount = method.parametersCount();
                if (paramCount == 0 && method.returnType().kind() != Type.Kind.VOID) {
                    collectReferencedClasses(method.returnType(), worklist);
                } else if (paramCount == 1) {
                    collectReferencedClasses(method.parameterType(0), worklist);
                } else if (paramCount == 2
                        && (method.hasDeclaredAnnotation(JSON_ANY_SETTER)
                                || method.hasDeclaredAnnotation(JQ_ANY_SETTER))) {
                    collectReferencedClasses(method.parameterType(1), worklist);
                }
            }
            if (info.isSealed()) {
                for (DotName permitted : info.permittedSubclasses()) {
                    worklist.add(permitted);
                }
            }
            collectSubtypeAnnotations(info, worklist);
        }
        return models;
    }

    /**
     * Best-effort reflection walk for a class missing from the index (an
     * external JAR without an index dependency): superclass, interfaces,
     * fields, constructor/method signatures, record components, and sealed
     * permits. The class is loaded without initialization; linkage errors
     * on one member leave the rest of the walk intact.
     *
     * <p>Members are filtered like the Jandex walk: static creator
     * factories contribute their parameters, other static methods are
     * skipped, and instance methods contribute a 0-arg return type, a
     * 1-arg parameter type, or the value parameter of an any-setter.
     * Generic signatures may reference optional dependencies that are not
     * on the deployment classpath; those failures are contained per
     * member.</p>
     */
    private static void expandExternalClass(DotName name, ClassLoader loader, Queue<DotName> worklist) {
        if (loader == null) {
            return;
        }
        Class<?> type;
        try {
            type = Class.forName(name.toString(), false, loader);
        } catch (ClassNotFoundException | LinkageError | SecurityException e) {
            return;
        }
        try {
            if (type.getSuperclass() != null) {
                collectReflectClass(type.getSuperclass(), worklist);
            }
            for (Class<?> iface : type.getInterfaces()) {
                collectReflectClass(iface, worklist);
            }
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    collectReflectTypeQuietly(field::getGenericType, worklist);
                }
            }
            for (java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) {
                collectReflectTypesQuietly(constructor::getGenericParameterTypes, worklist);
            }
            for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()
                        || method.getName().equals("<clinit>")) {
                    continue;
                }
                if (hasReflectAnnotation(method, JSON_CREATOR)
                        || hasReflectAnnotation(method, JQ_CREATOR)
                        || hasReflectAnnotation(method, JSONB_CREATOR)) {
                    collectReflectTypesQuietly(method::getGenericParameterTypes, worklist);
                    continue;
                }
                if (Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                int paramCount = method.getParameterCount();
                if (paramCount == 0 && method.getReturnType() != void.class) {
                    collectReflectTypeQuietly(method::getGenericReturnType, worklist);
                } else if (paramCount == 1) {
                    collectReflectTypeQuietly(
                            () -> method.getGenericParameterTypes()[0], worklist);
                } else if (paramCount == 2
                        && (hasReflectAnnotation(method, JSON_ANY_SETTER)
                                || hasReflectAnnotation(method, JQ_ANY_SETTER))) {
                    collectReflectTypeQuietly(
                            () -> method.getGenericParameterTypes()[1], worklist);
                }
            }
            if (type.isRecord()) {
                for (java.lang.reflect.RecordComponent component : type.getRecordComponents()) {
                    collectReflectTypeQuietly(component::getGenericType, worklist);
                }
            }
            if (type.isSealed()) {
                collectReflectClassesQuietly(type::getPermittedSubclasses, worklist);
            }
            collectReflectSubtypeAnnotations(type, worklist);
        } catch (LinkageError | SecurityException
                | java.lang.TypeNotPresentException
                | java.lang.reflect.MalformedParameterizedTypeException e) {
            // Keep the partial closure discovered before the failure.
        }
    }

    private static void collectReflectTypeQuietly(
            java.util.function.Supplier<java.lang.reflect.Type> supplier,
            Queue<DotName> worklist) {
        try {
            collectReflectType(supplier.get(), worklist);
        } catch (java.lang.TypeNotPresentException
                | java.lang.reflect.MalformedParameterizedTypeException
                | LinkageError | SecurityException e) {
            // A missing optional dependency must not abort the walk.
        }
    }

    private static void collectReflectTypesQuietly(
            java.util.function.Supplier<java.lang.reflect.Type[]> supplier,
            Queue<DotName> worklist) {
        for (java.lang.reflect.Type paramType : supplierQuietly(supplier)) {
            collectReflectTypeQuietly(() -> paramType, worklist);
        }
    }

    private static void collectReflectClassesQuietly(
            java.util.function.Supplier<Class<?>[]> supplier, Queue<DotName> worklist) {
        try {
            for (Class<?> permitted : supplier.get()) {
                collectReflectClass(permitted, worklist);
            }
        } catch (java.lang.TypeNotPresentException
                | java.lang.reflect.MalformedParameterizedTypeException
                | LinkageError | SecurityException e) {
            // A missing optional dependency must not abort the walk.
        }
    }

    private static java.lang.reflect.Type[] supplierQuietly(
            java.util.function.Supplier<java.lang.reflect.Type[]> supplier) {
        try {
            return supplier.get();
        } catch (java.lang.TypeNotPresentException
                | java.lang.reflect.MalformedParameterizedTypeException
                | LinkageError | SecurityException e) {
            return new java.lang.reflect.Type[0];
        }
    }

    private static boolean hasReflectAnnotation(java.lang.reflect.Method method, DotName name) {
        try {
            for (java.lang.annotation.Annotation annotation : method.getDeclaredAnnotations()) {
                if (annotation.annotationType().getName().equals(name.toString())) {
                    return true;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            // An annotation type from a missing optional dependency must
            // not abort the walk for this member.
            return false;
        }
        return false;
    }

    /**
     * Read subtype declarations reflectively for an unindexed class:
     * Jackson {@code @JsonSubTypes}, jjq {@code @JqType.mappings}, and
     * {@code @JqKeys} rules/default. Annotation classes are compared by
     * name so Jackson remains an optional dependency of the deployment
     * module.
     */
    private static void collectReflectSubtypeAnnotations(Class<?> type, Queue<DotName> worklist) {
        for (java.lang.annotation.Annotation annotation : type.getDeclaredAnnotations()) {
            try {
                String annotationName = annotation.annotationType().getName();
                if (annotationName.equals(JSON_SUB_TYPES.toString())) {
                    java.lang.reflect.Method value =
                            annotation.annotationType().getMethod("value");
                    for (Object entry : (Object[]) value.invoke(annotation)) {
                        java.lang.reflect.Method subtype =
                                entry.getClass().getMethod("value");
                        collectReflectClass((Class<?>) subtype.invoke(entry), worklist);
                    }
                } else if (annotationName.equals(JSONB_TYPE_INFO.toString())) {
                    java.lang.reflect.Method value =
                            annotation.annotationType().getMethod("value");
                    Object entries = value.invoke(annotation);
                    if (entries instanceof Object[] array) {
                        for (Object entry : array) {
                            if (!(entry instanceof java.lang.annotation.Annotation subtypeAnn)) {
                                continue;
                            }
                            java.lang.reflect.Method subtype =
                                    subtypeAnn.annotationType().getMethod("type");
                            collectReflectClass((Class<?>) subtype.invoke(subtypeAnn), worklist);
                        }
                    }
                } else if (annotationName.equals(JQ_TYPE.toString())) {
                    java.lang.reflect.Method mappings =
                            annotation.annotationType().getMethod("mappings");
                    for (Object entry : (Object[]) mappings.invoke(annotation)) {
                        java.lang.reflect.Method subtype =
                                entry.getClass().getMethod("type");
                        collectReflectClass((Class<?>) subtype.invoke(entry), worklist);
                    }
                } else if (annotationName.equals(JQ_KEYS.toString())) {
                    java.lang.reflect.Method value =
                            annotation.annotationType().getMethod("value");
                    for (Object entry : (Object[]) value.invoke(annotation)) {
                        java.lang.reflect.Method subtype =
                                entry.getClass().getMethod("type");
                        collectReflectClass((Class<?>) subtype.invoke(entry), worklist);
                    }
                    java.lang.reflect.Method defaultSubtype =
                            annotation.annotationType().getMethod("defaultSubtype");
                    Class<?> def = (Class<?>) defaultSubtype.invoke(annotation);
                    if (def != java.lang.Void.class) {
                        collectReflectClass(def, worklist);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                // An unsupported annotation shape must not fail the walk.
            }
        }
    }

    private static void collectReflectClass(Class<?> type, Queue<DotName> out) {
        if (type == null) {
            return;
        }
        if (type.isArray()) {
            collectReflectClass(type.getComponentType(), out);
            return;
        }
        if (type.isPrimitive() || type == void.class) {
            return;
        }
        String name = type.getName();
        if (!isExcludedName(name)) {
            out.add(DotName.createSimple(name));
        }
    }

    private static void collectReflectType(java.lang.reflect.Type type, Queue<DotName> out) {
        if (type instanceof Class<?> clazz) {
            collectReflectClass(clazz, out);
        } else if (type instanceof java.lang.reflect.ParameterizedType parameterized) {
            collectReflectType(parameterized.getRawType(), out);
            for (java.lang.reflect.Type arg : parameterized.getActualTypeArguments()) {
                collectReflectType(arg, out);
            }
        } else if (type instanceof java.lang.reflect.GenericArrayType array) {
            collectReflectType(array.getGenericComponentType(), out);
        } else if (type instanceof java.lang.reflect.WildcardType wildcard) {
            for (java.lang.reflect.Type bound : wildcard.getUpperBounds()) {
                collectReflectType(bound, out);
            }
            for (java.lang.reflect.Type bound : wildcard.getLowerBounds()) {
                collectReflectType(bound, out);
            }
        } else if (type instanceof java.lang.reflect.TypeVariable<?> variable) {
            for (java.lang.reflect.Type bound : variable.getBounds()) {
                collectReflectType(bound, out);
            }
        }
    }

    private static void collectSubtypeAnnotations(ClassInfo info, Queue<DotName> worklist) {
        AnnotationInstance jsonSubTypes = info.declaredAnnotation(JSON_SUB_TYPES);
        if (jsonSubTypes != null && jsonSubTypes.value() != null) {
            for (AnnotationInstance entry : jsonSubTypes.value().asNestedArray()) {
                AnnotationValue val = entry.value();
                if (val != null && val.kind() == AnnotationValue.Kind.CLASS) {
                    worklist.add(val.asClass().name());
                }
            }
        }
        AnnotationInstance jsonbTypeInfo = info.declaredAnnotation(JSONB_TYPE_INFO);
        if (jsonbTypeInfo != null && jsonbTypeInfo.value() != null) {
            for (AnnotationInstance entry : jsonbTypeInfo.value().asNestedArray()) {
                AnnotationValue val = entry.value("type");
                if (val != null && val.kind() == AnnotationValue.Kind.CLASS) {
                    worklist.add(val.asClass().name());
                }
            }
        }
        AnnotationInstance jqType = info.declaredAnnotation(JQ_TYPE);
        if (jqType != null && jqType.value("mappings") != null) {
            for (AnnotationInstance entry : jqType.value("mappings").asNestedArray()) {
                AnnotationValue val = entry.value("type");
                if (val != null && val.kind() == AnnotationValue.Kind.CLASS) {
                    worklist.add(val.asClass().name());
                }
            }
        }
        AnnotationInstance jqKeys = info.declaredAnnotation(JQ_KEYS);
        if (jqKeys != null) {
            if (jqKeys.value() != null) {
                for (AnnotationInstance entry : jqKeys.value().asNestedArray()) {
                    AnnotationValue val = entry.value("type");
                    if (val != null && val.kind() == AnnotationValue.Kind.CLASS) {
                        worklist.add(val.asClass().name());
                    }
                }
            }
            AnnotationValue def = jqKeys.value("defaultSubtype");
            if (def != null && def.kind() == AnnotationValue.Kind.CLASS) {
                worklist.add(def.asClass().name());
            }
        }
    }

    private static void collectReferencedClasses(Type type, Queue<DotName> out) {
        if (type == null) return;
        switch (type.kind()) {
            case CLASS -> {
                DotName name = type.asClassType().name();
                if (!isExcludedName(name.toString())) {
                    out.add(name);
                }
            }
            case PARAMETERIZED_TYPE -> {
                ParameterizedType pt = type.asParameterizedType();
                if (!isExcludedName(pt.name().toString())) {
                    out.add(pt.name());
                }
                for (Type arg : pt.arguments()) {
                    collectReferencedClasses(arg, out);
                }
            }
            case ARRAY -> collectReferencedClasses(type.asArrayType().constituent(), out);
            case WILDCARD_TYPE -> {
                collectReferencedClasses(type.asWildcardType().extendsBound(), out);
                collectReferencedClasses(type.asWildcardType().superBound(), out);
            }
            default -> {
                // PRIMITIVE, VOID, TYPE_VARIABLE, etc.
            }
        }
    }

    private static Type unwrapResponseType(Type type) {
        Type current = type;
        while (current.kind() == Type.Kind.PARAMETERIZED_TYPE
                && SINGLE_ARG_WRAPPERS.contains(current.name().toString())) {
            List<Type> args = current.asParameterizedType().arguments();
            if (args.size() != 1) break;
            current = args.get(0);
        }
        return current;
    }

    private static boolean isBoundParameter(MethodParameterInfo param) {
        for (DotName binding : BINDING_ANNOTATIONS) {
            if (param.annotation(binding) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJsonMedia(MethodInfo method, ClassInfo owner, DotName consumesOrProduces) {
        AnnotationInstance ann = method.annotation(consumesOrProduces);
        if (ann == null) {
            ann = owner.declaredAnnotation(consumesOrProduces);
        }
        if (ann == null || ann.value() == null) {
            return true;
        }
        boolean sseJson = consumesOrProduces.equals(JAX_PRODUCES)
                && isSseJson(method, owner, ann);
        for (String media : ann.value().asStringArray()) {
            if (isJsonMediaType(media) || sseJson) {
                return true;
            }
        }
        return false;
    }

    /** SSE defaults non-text elements to JSON; @RestStreamElementType can narrow it. */
    private static boolean isSseJson(MethodInfo method, ClassInfo owner, AnnotationInstance produces) {
        boolean sse = false;
        for (String media : produces.value().asStringArray()) {
            if (media.toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
                sse = true;
                break;
            }
        }
        if (!sse) return false;
        AnnotationInstance element = method.annotation(REST_STREAM_ELEMENT_TYPE);
        if (element == null) element = owner.declaredAnnotation(REST_STREAM_ELEMENT_TYPE);
        if (element == null || element.value() == null) return true;
        return isJsonMediaType(element.value().asString());
    }

    private static boolean isJsonMediaType(String media) {
        String lower = media.toLowerCase(Locale.ROOT);
        return lower.contains("json") || lower.equals("*/*") || lower.equals("application/*");
    }
}
