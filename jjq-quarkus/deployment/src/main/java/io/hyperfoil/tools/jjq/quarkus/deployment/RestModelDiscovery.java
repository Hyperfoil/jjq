package io.hyperfoil.tools.jjq.quarkus.deployment;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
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
    private static final DotName REGISTER_REST_CLIENT =
            DotName.createSimple("org.eclipse.microprofile.rest.client.inject.RegisterRestClient");
    private static final DotName JAVA_LIST = DotName.createSimple(java.util.List.class.getName());

    private static final DotName JSON_SUB_TYPES =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonSubTypes");
    private static final DotName JSON_ANY_SETTER =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonAnySetter");
    private static final DotName JQ_ANY_SETTER =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqAnySetter");
    private static final DotName JSON_CREATOR =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonCreator");
    private static final DotName JQ_CREATOR =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqCreator");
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
                boolean isClient = owner.isInterface()
                        || owner.declaredAnnotation(REGISTER_REST_CLIENT) != null;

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

        Set<String> allModels = expandTransitiveClosure(index, worklist);
        return new Result(readBodies, readLists, readArrays, allModels);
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

    private static Set<String> expandTransitiveClosure(IndexView index, Queue<DotName> worklist) {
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
                        || method.hasDeclaredAnnotation(JQ_CREATOR)) {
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
        for (String media : ann.value().asStringArray()) {
            String lower = media.toLowerCase(Locale.ROOT);
            if (lower.contains("json") || lower.equals("*/*") || lower.equals("application/*")) {
                return true;
            }
        }
        return false;
    }
}
