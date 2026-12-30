package io.hyperfoil.tools.jjq.mapper.processor;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.mapper.JqAccess;
import io.hyperfoil.tools.jjq.mapper.JqAdapter;
import io.hyperfoil.tools.jjq.mapper.JqAlias;
import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
import io.hyperfoil.tools.jjq.mapper.JqBuilder;
import io.hyperfoil.tools.jjq.mapper.JqCreator;
import io.hyperfoil.tools.jjq.mapper.JqField;
import io.hyperfoil.tools.jjq.mapper.JqFormat;
import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.JqOrder;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.mapper.JqVisibility;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedOptions;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ErrorType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.SimpleTypeVisitor9;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Annotation processor that generates optimized mapping classes for records
 * annotated with {@link JqMapped}.
 *
 * <p>For each annotated record, generates a {@code ClassName_JqMapping} class
 * that extends {@link io.hyperfoil.tools.jjq.mapper.GeneratedMapping} with
 * direct constructor calls, direct accessor calls, and inlined type conversions.</p>
 */
@SupportedAnnotationTypes("io.hyperfoil.tools.jjq.mapper.JqMapped")
@SupportedOptions({
        JqMapperProcessor.OPT_NATIVE_IMAGE_METADATA,
        JqMapperProcessor.OPT_NATIVE_IMAGE_METADATA_PATH
})
public class JqMapperProcessor extends AbstractProcessor {

    /** Processor option ({@code -Ajjq.nativeImage.metadata=false}) to disable emitting {@code reachability-metadata.json}. */
    static final String OPT_NATIVE_IMAGE_METADATA = "jjq.nativeImage.metadata";

    /** Optional custom resource path under {@code CLASS_OUTPUT} for {@code reachability-metadata.json}. */
    static final String OPT_NATIVE_IMAGE_METADATA_PATH = "jjq.nativeImage.metadataPath";

    private final ReachabilityMetadataGenerator nativeMetadata = new ReachabilityMetadataGenerator();
    private final Set<String> generatedTargetBinaryNames = new java.util.LinkedHashSet<>();
    private final List<TypeElement> generatedRootTypes = new ArrayList<>();
    private final List<TypeElement> reflectionOnlyRootTypes = new ArrayList<>();

    /** Creates a new JqMapperProcessor. */
    public JqMapperProcessor() {}

    /**
     * Renders a {@link TypeMirror} as a source-level type name without
     * annotations. {@code TypeMirror.toString()} includes type-use
     * annotations (e.g. bean-validation annotations on record components),
     * which is invalid Java in generated code.
     *
     * @param mirror the type to render
     * @return the annotation-free type name
     */
    static String unannotatedTypeName(TypeMirror mirror) {
        return mirror.accept(new SimpleTypeVisitor9<String, Void>() {
            @Override
            public String visitDeclared(DeclaredType t, Void unused) {
                StringBuilder sb = new StringBuilder(
                        ((TypeElement) t.asElement()).getQualifiedName().toString());
                if (!t.getTypeArguments().isEmpty()) {
                    sb.append('<');
                    boolean first = true;
                    for (TypeMirror arg : t.getTypeArguments()) {
                        if (!first) sb.append(", ");
                        first = false;
                        sb.append(arg.accept(this, null));
                    }
                    sb.append('>');
                }
                return sb.toString();
            }

            @Override
            public String visitArray(ArrayType t, Void unused) {
                return t.getComponentType().accept(this, null) + "[]";
            }

            @Override
            public String visitPrimitive(PrimitiveType t, Void unused) {
                // toString() would carry type-use annotations; map by kind instead.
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
            public String visitTypeVariable(TypeVariable t, Void unused) {
                return t.asElement().getSimpleName().toString();
            }

            @Override
            public String visitWildcard(WildcardType t, Void unused) {
                if (t.getExtendsBound() != null) {
                    return "? extends " + t.getExtendsBound().accept(this, null);
                }
                if (t.getSuperBound() != null) {
                    return "? super " + t.getSuperBound().accept(this, null);
                }
                return "?";
            }

            @Override
            public String visitError(ErrorType t, Void unused) {
                return t.toString();
            }

            @Override
            protected String defaultAction(TypeMirror t, Void unused) {
                return t.toString();
            }
        }, null);
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        // Track generated mapping class names per package for registry generation
        var mappingsByPackage = new java.util.LinkedHashMap<String, List<String>>();

        for (Element element : roundEnv.getElementsAnnotatedWith(JqMapped.class)) {
            if (element.getKind() != ElementKind.RECORD && element.getKind() != ElementKind.CLASS) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqMapped can only be applied to record or class types", element);
                continue;
            }
            TypeElement typeElement = (TypeElement) element;
            if (!typeElement.getTypeParameters().isEmpty()) {
                // Generic declarations stay on the reflection path (issue
                // #283): generated code cannot express owner type variables
                // (raw GeneratedMapping<T> plus unresolvable T references
                // do not compile), and the runtime TypeBindings context
                // binds them correctly per call. A note, never an error:
                // the bean keeps working.
                processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                        "@JqMapped on generic " + typeElement.getQualifiedName()
                                + " uses the reflection path with per-call type"
                                + " variable resolution (bind it through a"
                                + " parameterized type, e.g. TypeToken)",
                        element);
                reflectionOnlyRootTypes.add(typeElement);
                continue;
            }
            TypeMirror typeAdapter = typeLevelJsonbAdapter(typeElement);
            if (typeAdapter != null) {
                String mappingClassName = generateJsonbTypeAdapterMapping(typeElement, typeAdapter);
                if (mappingClassName != null) {
                    String pkg = processingEnv.getElementUtils().getPackageOf(typeElement)
                            .getQualifiedName().toString();
                    mappingsByPackage.computeIfAbsent(pkg, k -> new ArrayList<>())
                            .add(mappingClassName);
                    recordGeneratedMappingMetadata(typeElement, pkg, mappingClassName);
                }
                continue;
            }
            String reflectionOnly = reflectionOnlyFeature(typeElement);
            if (reflectionOnly != null) {
                // Correctness before speed: a generated mapping that ignores
                // these markers would change the wire form. The reflection
                // ClassMapping path honors them.
                processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                        "@JqMapped type " + typeElement.getQualifiedName() + " uses "
                                + reflectionOnly + " — staying on the reflection path",
                        element);
                reflectionOnlyRootTypes.add(typeElement);
                continue;
            }
            String mappingClassName;
            if (element.getKind() == ElementKind.RECORD) {
                mappingClassName = processRecord(typeElement);
            } else {
                mappingClassName = processClass(typeElement);
            }
            if (mappingClassName != null) {
                String pkg = processingEnv.getElementUtils().getPackageOf(typeElement).getQualifiedName().toString();
                mappingsByPackage.computeIfAbsent(pkg, k -> new ArrayList<>()).add(mappingClassName);
                recordGeneratedMappingMetadata(typeElement, pkg, mappingClassName);
            }
        }

        // Generate one JqMappingRegistry per package
        for (var entry : mappingsByPackage.entrySet()) {
            generateRegistry(entry.getKey(), entry.getValue());
        }

        if (roundEnv.processingOver() && !roundEnv.errorRaised()) {
            emitNativeImageMetadata();
        }

        return true;
    }

    private void recordGeneratedMappingMetadata(TypeElement typeElement, String pkg,
            String mappingClassName) {
        String targetBinary = processingEnv.getElementUtils().getBinaryName(typeElement).toString();
        String mappingBinary = pkg.isEmpty() ? mappingClassName : pkg + "." + mappingClassName;
        List<String> polyAncestors = ReachabilityMetadataGenerator.polymorphicAncestorBinaryNames(
                typeElement, processingEnv.getElementUtils(), processingEnv.getTypeUtils());
        nativeMetadata.recordGeneratedMapping(targetBinary, mappingBinary,
                new ReachabilityMetadataGenerator.CollectionOfStrings(polyAncestors));
        generatedTargetBinaryNames.add(targetBinary);
        generatedRootTypes.add(typeElement);
    }

    private void emitNativeImageMetadata() {
        String enabledOpt = processingEnv.getOptions().get(OPT_NATIVE_IMAGE_METADATA);
        if ("false".equalsIgnoreCase(enabledOpt)) {
            return;
        }
        if (generatedRootTypes.isEmpty() && reflectionOnlyRootTypes.isEmpty()) {
            return;
        }
        nativeMetadata.resolveReferencedTypes(generatedRootTypes, reflectionOnlyRootTypes,
                generatedTargetBinaryNames, processingEnv);
        if (nativeMetadata.isEmpty()) {
            return;
        }
        String customPath = processingEnv.getOptions().get(OPT_NATIVE_IMAGE_METADATA_PATH);
        String resourcePath = (customPath != null && !customPath.isBlank())
                ? customPath.replaceFirst("^/+", "")
                : nativeMetadata.defaultResourcePath();
        try {
            FileObject resource = processingEnv.getFiler().createResource(
                    StandardLocation.CLASS_OUTPUT, "", resourcePath);
            try (PrintWriter writer = new PrintWriter(resource.openWriter())) {
                writer.print(nativeMetadata.toJson());
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write GraalVM reachability metadata " + resourcePath
                            + ": " + e.getMessage());
        }
    }

    /**
     * Process a single {@code @JqMapped} record and generate its mapping class.
     * @return the simple mapping class name (e.g., "User_JqMapping"), or null on error
     */
    private String processRecord(TypeElement recordType) {
        // Resolve class-level @JqInclude and @JqNaming
        String classInclusion = resolveClassInclusion(recordType);
        JqNaming.Strategy namingStrategy = resolveNamingStrategy(recordType);
        String mappingPackage = processingEnv.getElementUtils().getPackageOf(recordType)
                .getQualifiedName().toString();

        // Any-setter/getter first: any-getter-backed components are suppressed (issue #88.1)
        AnyInfo recordAnyInfo = resolveAnyInfo(recordType);
        ClassIgnored recordClassIgnored = resolveJacksonIgnoredProperties(recordType);

        // Collect record component metadata
        List<ComponentInfo> components = new ArrayList<>();
        // Required wire names in declaration order (absent keys fail binding).
        List<String> componentRequired = new ArrayList<>();
        // Shared CONV_ field names per converter class (issue #116)
        var convFields = new java.util.LinkedHashMap<String, String>();
        var usedConvNames = new java.util.HashSet<String>();
        for (Element enclosed : recordType.getEnclosedElements()) {
            if (enclosed instanceof RecordComponentElement rc) {
                String name = rc.getSimpleName().toString();
                String typeName = unannotatedTypeName(rc.asType());
                boolean ignored = rc.getAnnotation(JqIgnore.class) != null
                        || hasJacksonJsonIgnoreForRecord(rc, recordType)
                        || hasJsonbTransientForRecord(rc, recordType)
                        || recordClassIgnored.bothDirections().contains(name);
                // One-direction residuals (issue #286), mirroring the POJO loop.
                boolean classSkipSer = !ignored
                        && recordClassIgnored.serIgnored().contains(name);
                boolean classSkipDeser = !ignored
                        && recordClassIgnored.deserIgnored().contains(name);
                if (!ignored && recordAnyInfo.hasGetter()
                        && (name.equals(recordAnyInfo.getterName())
                            || name.equals(anyGetterPropertyName(recordAnyInfo.getterName())))) {
                    ignored = true;
                }

                // Apply naming strategy for default expression
                String jsonName = namingStrategy.transform(name);
                JqField jqField = rc.getAnnotation(JqField.class);
                // Direct read is safe: JqName is compiled, and String values never mirror
                JqName jqNameAnn = rc.getAnnotation(JqName.class);
                String jqName = jqNameAnn != null && !jqNameAnn.value().isEmpty()
                        ? jqNameAnn.value() : null;
                if (jqField != null && jqName != null) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "@JqName and @JqField conflict on '" + name
                                    + "': rename the key or query it, not both",
                            rc);
                    return null;
                }
                String jqExpr;
                if (jqField != null) {
                    jqExpr = jqField.value();
                    // Validate the jq expression at compile time
                    try {
                        JqProgram.compile(jqExpr);
                    } catch (Exception e) {
                        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                                "Invalid jq expression in @JqField(\"" + jqExpr + "\"): " + e.getMessage(), rc);
                        return null;
                    }
                } else {
                    // Explicit @JqName wins over naming strategy and bridges;
                    // bridge renames apply only without one (issue #103)
                    if (jqName != null) {
                        jsonName = jqName;
                    } else {
                        String renamed = bridgeRenameForRecord(rc, recordType);
                        if (renamed != null) jsonName = renamed;
                    }
                    jqExpr = fieldProgram(jsonName);
                }

                // Resolve field-level @JqInclude (overrides class-level), else the
                // bridged @JsonInclude default (mirrors the reflection path)
                JqInclude fieldInclude = rc.getAnnotation(JqInclude.class);
                String inclusion;
                if (fieldInclude != null) {
                    inclusion = fieldInclude.value().name();
                } else {
                    String bridged = bridgeInclusionForRecord(rc, recordType);
                    inclusion = bridged != null ? bridged : classInclusion;
                }

                String serName = (jqField != null) ? name : jsonName; // @JqField overrides naming
                Element recordField = recordBackingField(recordType, rc);
                Element recordAccessor = recordAccessorMethod(recordType, rc);
                AdapterInfo adapter = resolveAdapterInfo(rc, rc.asType(), mappingPackage);
                if (adapter == null && rc.getAnnotation(JqAdapter.class) != null) return null;
                String converterClass = resolveConverterClass(rc);
                if (converterClass != null && !validateConverter(rc, mappingPackage)) return null;
                if (!ignored && converterClass == null && adapter == null) {
                    String bridged = resolveBridgeConverterClass(recordType,
                            new Element[]{rc, recordField, recordAccessor}, rc,
                            recordType, rc.asType(), mappingPackage,
                            name + "' of " + recordType.getQualifiedName());
                    if ("".equals(bridged)) return null;
                    converterClass = bridged;
                }
                String converterField = converterClass != null && !ignored
                        ? converterFieldFor(convFields, usedConvNames, converterClass)
                        : null;

                // Native @JqAccess wins over the bridged access (issue #113)
                String rcAccess = nativeAccess(rc);
                if (rcAccess == null) rcAccess = resolveJacksonAccess(rc, recordType);
                boolean rcSkipSer = classSkipSer || "WRITE_ONLY".equals(rcAccess)
                        || recordAccessorTransient(recordType, rc);
                boolean rcSkipDeser = classSkipDeser || "READ_ONLY".equals(rcAccess);
                if (!ignored && (rc.getAnnotation(JqRequired.class) != null
                        || bridgeRequired(rc, recordType))) {
                    componentRequired.add(jsonName);
                }
                // @JsonAlias cannot target RECORD_COMPONENT, so on records it
                // lands on the backing field (issue #286): same fallback as
                // bridgeRenameForRecord.
                java.util.List<String> compAliases = resolveRecordAliases(rc, recordType);
                if (!compAliases.isEmpty() && jqField != null) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "@JqAlias and @JqField conflict on '" + name
                                    + "': programs do not read keys",
                            rc);
                    return null;
                }
                java.util.List<String> compViews = resolveRecordViews(rc, recordType);
                if (!viewsAccessible(compViews, mappingPackage)) return null;
                java.util.List<String> compSecureRoles = resolveRecordSecureRoles(rc, recordType);
                JqFormat.Spec compFormat = resolveFormatSpec(rc, recordAccessor, null,
                        recordType, recordType, typeName,
                        "'" + name + "' of " + recordType.getQualifiedName());
                Boolean compStringShape = resolveShapeFlag(rc, recordType, typeName,
                        rc.asType(), "'" + name + "' of " + recordType.getQualifiedName());
                if (compStringShape == null) return null;
                if (compFormat == null
                        && (hasJsonbDateFormatPatternMarker(rc)
                            || hasJsonbDateFormatPatternMarker(recordAccessor)
                            || ((hasPatternMarker(rc) || hasPatternMarker(recordAccessor))
                                && !isNumberTypeName(typeName)
                                && !isBooleanTypeName(typeName)))) return null;
                components.add(new ComponentInfo(name, serName, typeName, jqExpr, ignored, jqField != null, inclusion, converterClass,
                        isRecordType(rc.asType()), isMappedNestedType(rc.asType()),
                        rcSkipSer, rcSkipDeser, adapter, converterField,
                        compAliases, compFormat, compStringShape, compViews, compSecureRoles));
            }
        }

        // Generate the mapping class
        String packageName = mappingPackage;
        String recordQualifiedName = recordType.getQualifiedName().toString();

        // For nested records (e.g., Outer.Inner), compute the source-level name
        // that works in generated code: "Outer.Inner" (using dots, not $)
        String recordSourceName;
        if (!packageName.isEmpty() && recordQualifiedName.startsWith(packageName + ".")) {
            recordSourceName = recordQualifiedName.substring(packageName.length() + 1);
        } else {
            recordSourceName = recordQualifiedName;
        }
        // Mapping class name uses underscore-separated nesting: Outer_Inner_JqMapping
        String mappingClassName = recordSourceName.replace('.', '_') + "_JqMapping";
        String qualifiedMappingName = packageName.isEmpty() ? mappingClassName : packageName + "." + mappingClassName;

        CreatorInfo recordCreator = resolveCreatorInfo(recordType, recordSourceName, packageName,
                convFields, usedConvNames);
        if (recordCreator == null && hasCreatorMarker(recordType)) return null;
        var recordViewsByJson = new java.util.HashMap<String, java.util.List<String>>();
        for (ComponentInfo component : components) {
            if (component.views() != null) {
                recordViewsByJson.put(component.jsonName(), component.views());
            }
        }
        recordCreator = mergeCreatorViews(recordCreator, recordViewsByJson);
        if (hasBuilderMarker(recordType)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Builder configuration on record " + recordType.getQualifiedName()
                            + " needs a POJO — records construct through their canonical"
                            + " constructor or a @JqCreator creator",
                    recordType);
            return null;
        }
        List<String> recordRequired = resolveRequiredWires(recordType, components, componentRequired,
                recordCreator);
        if (recordRequired == null) return null;
        JqOrder.Spec recordOrder = orderSpecFor(recordType, components,
                ComponentInfo::name, ComponentInfo::jsonName);
        if (!validateOrderSpec(recordType, components, ComponentInfo::jsonName, recordOrder)) return null;
        String source = MappingCodeGenerator.generate(
                packageName, recordSourceName, recordQualifiedName, mappingClassName, components,
                recordAnyInfo, recordCreator, recordRequired, recordOrder,
                recordClassIgnored.deserIgnored(), recordClassIgnored.ignoreUnknown(),
                this::isMappedTypeName, this::resolveEnumWires);

        // Write the generated source file
        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedMappingName, recordType);
            try (PrintWriter writer = new PrintWriter(file.openWriter())) {
                writer.print(source);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write generated mapping: " + e.getMessage(), recordType);
            return null;
        }
        return mappingClassName;
    }

    /**
     * Process a single {@code @JqMapped} POJO class and generate its mapping class.
     * @return the simple mapping class name (e.g., "User_JqMapping"), or null on error
     */
    private String processClass(TypeElement classType) {
        // Resolve class-level @JqInclude and @JqNaming
        String classInclusion = resolveClassInclusion(classType);
        JqNaming.Strategy namingStrategy = resolveNamingStrategy(classType);
        String mappingPackage = processingEnv.getElementUtils().getPackageOf(classType)
                .getQualifiedName().toString();

        // Any-setter/getter first: any-getter-backed properties are suppressed (issue #88.1)
        AnyInfo pojoAnyInfo = resolveAnyInfo(classType);
        ClassIgnored pojoClassIgnored = resolveJacksonIgnoredProperties(classType);

        // Getter visibility per class (issue #89): AutoDetect NONE suppresses getX/isX.
        // Native @JqVisibility NONE ORs in on top; bridges still apply under ANY (issue #114).
        boolean[] noGetters = jacksonGetterSuppression(classType);
        JqVisibility visibility = classType.getAnnotation(JqVisibility.class);
        if (visibility != null) {
            if (visibility.getters() == JqVisibility.Visibility.NONE) noGetters[0] = true;
            if (visibility.isGetters() == JqVisibility.Visibility.NONE) noGetters[1] = true;
        }

        // Collect field metadata (declared fields only, skip static/synthetic)
        List<PropertyInfo> properties = new ArrayList<>();
        // Required wire names in declaration order (absent keys fail binding).
        List<String> propertyRequired = new ArrayList<>();
        // Shared CONV_ field names per converter class (issue #116)
        var convFields = new java.util.LinkedHashMap<String, String>();
        var usedConvNames = new java.util.HashSet<String>();
        // Conventional accessor elements across the whole inheritance chain
        // (issue #286 review), split by SHAPE so wrong-arity overloads can
        // never shadow the real accessor (getFoo(int) declared before
        // getFoo() used to win putIfAbsent and hide its annotations).
        // Binding-strategy decisions use the CALLABLE maps — non-static,
        // right arity, accessible from the mapped class's package where the
        // mapping is generated — so a private or cross-package-protected
        // "accessor" no longer produces generated calls that cannot compile.
        // The annotation universe is public-only, mirroring the runtime
        // bridge's Class.getMethod-based accessorsFirst scan. Subclass-first
        // collection keeps the most derived override.
        var callableGetters = new java.util.HashMap<String, javax.lang.model.element.ExecutableElement>();
        var callableSetters = new java.util.HashMap<String, javax.lang.model.element.ExecutableElement>();
        var publicGetters = new java.util.HashMap<String, javax.lang.model.element.ExecutableElement>();
        var publicSetters = new java.util.HashMap<String, javax.lang.model.element.ExecutableElement>();
        String mappedPackage = enclosingPackageName(classType);
        for (TypeElement level = classType; level != null; level = superclassOf(level)) {
            boolean sameLevelPackage = enclosingPackageName(level).equals(mappedPackage);
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) continue;
                javax.lang.model.element.ExecutableElement m =
                        (javax.lang.model.element.ExecutableElement) enclosed;
                if (m.getModifiers().contains(Modifier.STATIC)) continue;
                boolean pub = m.getModifiers().contains(Modifier.PUBLIC);
                boolean callable = pub
                        || (sameLevelPackage && !m.getModifiers().contains(Modifier.PRIVATE));
                if (m.getParameters().isEmpty()) {
                    if (callable) callableGetters.putIfAbsent(m.getSimpleName().toString(), m);
                    if (pub) publicGetters.putIfAbsent(m.getSimpleName().toString(), m);
                } else if (m.getParameters().size() == 1) {
                    if (callable) callableSetters.putIfAbsent(m.getSimpleName().toString(), m);
                    if (pub) publicSetters.putIfAbsent(m.getSimpleName().toString(), m);
                }
            }
        }

        // Fields across the inheritance chain, subclass first (issue #286):
        // an inherited name shadowed by a subclass field is skipped, exactly
        // like ClassMapping.forClass's seenFieldNames walk. Static,
        // transient, and compiler-synthetic fields are not properties
        // (transient mirrors ClassMapping; runtime skips synthetic).
        var seenFieldNames = new java.util.HashSet<String>();
        var fieldOwnerBinaryNames = new java.util.HashMap<String, String>();
        List<VariableElement> fields = new ArrayList<>();
        for (TypeElement level = classType; level != null; level = superclassOf(level)) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.FIELD) continue;
                VariableElement field = (VariableElement) enclosed;
                if (field.getModifiers().contains(Modifier.STATIC)) continue;
                if (field.getModifiers().contains(Modifier.TRANSIENT)) continue;
                if (field.getSimpleName().toString().startsWith("this$")) continue;
                if (!seenFieldNames.add(field.getSimpleName().toString())) continue;
                fields.add(field);
                fieldOwnerBinaryNames.put(field.getSimpleName().toString(),
                        processingEnv.getElementUtils().getBinaryName(level).toString());
            }
        }
        for (VariableElement field : fields) {

            String name = field.getSimpleName().toString();
            String typeName = unannotatedTypeName(field.asType());
            boolean ignored = field.getAnnotation(JqIgnore.class) != null
                    || hasJacksonJsonIgnore(field)
                    || pojoClassIgnored.bothDirections().contains(name);
            // One-direction residuals (issue #286): a name waived for ser
            // but not deser skips serialization, and vice versa — never a
            // full drop, mirroring the runtime ClassLevelIgnore votes.
            boolean classSkipSer = !ignored
                    && pojoClassIgnored.serIgnored().contains(name);
            boolean classSkipDeser = !ignored
                    && pojoClassIgnored.deserIgnored().contains(name);

            // Visibility flags once (hoisted: the rename merge and the
            // reflection-handle decision run before the strategy block).
            boolean isPublic = field.getModifiers().contains(Modifier.PUBLIC);
            boolean isFinal = field.getModifiers().contains(Modifier.FINAL);
            boolean isPrivate = field.getModifiers().contains(Modifier.PRIVATE);
            boolean inherited = field.getEnclosingElement() != classType;
            // Reflection-handle binding for everything the generated mapping
            // cannot touch directly (issue #286 review): private fields, and
            // non-public fields declared outside the mapped class's package —
            // the mapping is not a subclass of the declaring type, so a
            // cross-package protected/package-private superclass field needs
            // the handle exactly like runtime reflection does.
            boolean reflectionHandle = isPrivate
                    || (!isPublic && !enclosingPackageName((TypeElement) field.getEnclosingElement())
                            .equals(mappedPackage));
            String capitalized = Character.toUpperCase(name.charAt(0)) + name.substring(1);
            // Annotation-bearing accessors for this property (issue #286
            // review): resolved by shape, INDEPENDENT of binding strategy —
            // public 0-arg getter (isX only for boolean/Boolean), then the
            // public 1-arg setter: the runtime bridge's accessorsFirst
            // universe, which reads annotations regardless of field
            // visibility. Public fields, final fields, and visibility-
            // suppressed getters all still contribute annotations here.
            javax.lang.model.element.ExecutableElement annGetter =
                    publicGetters.get("get" + capitalized);
            if (annGetter == null
                    && (typeName.equals("boolean") || typeName.equals("java.lang.Boolean"))) {
                annGetter = publicGetters.get("is" + capitalized);
            }
            javax.lang.model.element.ExecutableElement annSetter =
                    publicSetters.get("set" + capitalized);

            // JSON-B §4.3 transient split: field-level drops both directions;
            // getter-only suppresses serialization, setter-only deserialization.
            boolean jsonbFieldTransient = hasJsonbTransient(field);
            boolean jsonbGetTransient = hasJsonbTransient(annGetter);
            boolean jsonbSetTransient = hasJsonbTransient(annSetter);
            if (!ignored && (jsonbFieldTransient
                    || (jsonbGetTransient && jsonbSetTransient))) {
                ignored = true;
            }

            // Apply naming strategy
            String jsonName = namingStrategy.transform(name);
            JqField jqField = field.getAnnotation(JqField.class);
            JqName jqNameAnn = field.getAnnotation(JqName.class);
            String jqName = jqNameAnn != null && !jqNameAnn.value().isEmpty()
                    ? jqNameAnn.value() : null;
            if (jqField != null && jqName != null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqName and @JqField conflict on '" + name
                                + "': rename the key or query it, not both",
                        field);
                return null;
            }
            // Bridge rename over the property, runtime selfThenAccessors
            // order (field, getter, setter) — hoisted because the #95.2
            // parity gate below and the jsonName logic both read it.
            String bridgedRename = bridgeRename(field);
            if (bridgedRename == null && annGetter != null) bridgedRename = bridgeRename(annGetter);
            if (bridgedRename == null && annSetter != null) bridgedRename = bridgeRename(annSetter);
            String jqExpr;
            if (jqField != null) {
                jqExpr = jqField.value();
                try {
                    JqProgram.compile(jqExpr);
                } catch (Exception e) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "Invalid jq expression in @JqField(\"" + jqExpr + "\"): " + e.getMessage(), field);
                    return null;
                }
            } else {
                // Explicit @JqName wins over naming strategy and bridges;
                // bridge renames apply only without one
                if (jqName != null) {
                    jsonName = jqName;
                } else if (bridgedRename != null) {
                    jsonName = bridgedRename;
                }
                jqExpr = fieldProgram(jsonName);
            }

            // Jackson parity (runtime #95.2 mirror, issue #286 review): a
            // non-public field with neither a public getter nor a public
            // setter (the runtime resolves accessors via Class.getMethod,
            // public-only) and no explicit opt-in (@JqField, @JqName, or a
            // bridge rename on the field or an accessor) is not a property —
            // ClassMapping.forClass skips it silently, so binding or
            // serializing it through a reflection handle would diverge from
            // reflection (and previously crashed mapping init with
            // NoSuchFieldException or failed to compile). Inherited private
            // and cross-package protected fields stay bindable exactly when
            // the runtime binds them: public accessors, or the opt-in, plus
            // the F_ handle walk for reads/writes.
            if (!isPublic && annGetter == null && annSetter == null
                    && jqField == null && jqNameAnn == null && bridgedRename == null
                    && !hasExplicitPropertyAnnotation(field, annGetter, annSetter)) {
                continue;
            }

            // Determine access strategy (visibility flags hoisted above)

            // Getter: public field, getX(), isX() for boolean.
            // AutoDetect NONE suppresses getX/isX binding (issue #89) -> setAccessible fallback
            String getterName;
            if (isPublic) {
                getterName = null; // direct field access
            } else if (!noGetters[0] && callableGetters.containsKey("get" + capitalized)) {
                getterName = "get" + capitalized;
            } else if (!noGetters[1]
                       && (typeName.equals("boolean") || typeName.equals("java.lang.Boolean"))
                       && callableGetters.containsKey("is" + capitalized)) {
                getterName = "is" + capitalized;
            } else {
                getterName = null; // will use setAccessible at runtime
            }

            // Setter: public field, setX()
            String setterName;
            if (isPublic && !isFinal) {
                setterName = null; // direct field access
            } else if (callableSetters.containsKey("set" + capitalized) && !isFinal) {
                setterName = "set" + capitalized;
            } else {
                setterName = null; // will use setAccessible at runtime, or read-only
            }

            // Resolve field-level @JqInclude (overrides class-level), else the
            // bridged @JsonInclude default (mirrors the reflection path).
            // The bridge checks the field first, then the getter, then the
            // setter (selfThenAccessors) — generated models (openapi-
            // generator style) carry @JsonInclude on getters.
            JqInclude fieldInclude = field.getAnnotation(JqInclude.class);
            String inclusion;
            if (fieldInclude != null) {
                inclusion = fieldInclude.value().name();
            } else {
                String bridged = bridgeInclusion(field);
                if (bridged == null && annGetter != null) bridged = bridgeInclusion(annGetter);
                if (bridged == null && annSetter != null) bridged = bridgeInclusion(annSetter);
                inclusion = bridged != null ? bridged : classInclusion;
            }

            String serName = (jqField != null) ? name : jsonName;
            AdapterInfo adapter = resolveAdapterInfo(field, field.asType(), mappingPackage);
            if (adapter == null && field.getAnnotation(JqAdapter.class) != null) return null;
            String converterClass = resolveConverterClass(field);
            if (converterClass != null && !validateConverter(field, mappingPackage)) return null;
            if (!ignored && converterClass == null && adapter == null) {
                TypeElement owner = field.getEnclosingElement() instanceof TypeElement te
                        ? te : classType;
                String bridged = resolveBridgeConverterClass(classType,
                        new Element[]{field, annGetter, annSetter}, field, owner,
                        field.asType(), mappingPackage,
                        name + "' of " + classType.getQualifiedName());
                if ("".equals(bridged)) return null;
                converterClass = bridged;
            }

            if (!ignored && pojoAnyInfo.hasGetter()
                    && ((getterName != null && getterName.equals(pojoAnyInfo.getterName()))
                        || name.equals(pojoAnyInfo.getterName())
                        || name.equals(anyGetterPropertyName(pojoAnyInfo.getterName())))) {
                ignored = true;
            }
            // Native @JqAccess wins over the bridged access (issue #113);
            // the bridged read merges accessors (issue #286).
            String fieldAccess = nativeAccess(field);
            if (fieldAccess == null) {
                fieldAccess = resolveJacksonAccess(field, classType);
                if (fieldAccess == null) {
                    fieldAccess = bridgeWithAccessors(field, annGetter, annSetter,
                            JqMapperProcessor::accessFromMirrors);
                }
            }
            boolean skipSer = classSkipSer
                    || "WRITE_ONLY".equals(fieldAccess)
                    || hasJacksonJsonIgnore(annGetter)
                    || jsonbFieldTransient || jsonbGetTransient;
            boolean skipDeser = classSkipDeser
                    || "READ_ONLY".equals(fieldAccess)
                    || hasJacksonJsonIgnore(annSetter)
                    || jsonbFieldTransient || jsonbSetTransient;
            String converterField = converterClass != null && !ignored
                    ? converterFieldFor(convFields, usedConvNames, converterClass)
                    : null;
            if (!ignored && (field.getAnnotation(JqRequired.class) != null
                    || bridgeRequired(field, null)
                    || Boolean.TRUE.equals(bridgeWithAccessors(field, annGetter, annSetter,
                            JqMapperProcessor::bridgeRequiredMirror)))) {
                propertyRequired.add(jsonName);
            }
            java.util.List<String> propAliases = new ArrayList<>(resolveElementAliases(field));
            java.util.List<String> accessorPlaced = accessorAliases(annGetter, annSetter);
            for (String accessorAlias : accessorPlaced) {
                if (!propAliases.contains(accessorAlias)) propAliases.add(accessorAlias);
            }
            if (!propAliases.isEmpty() && jqField != null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqAlias and @JqField conflict on '" + name
                                + "': programs do not read keys",
                        field);
                return null;
            }
            java.util.List<String> propViews = resolveViews(field, annGetter, annSetter);
            if (!viewsAccessible(propViews, mappingPackage)) return null;
            java.util.List<String> propSecureRoles = resolveSecureRoles(field, annGetter, annSetter);
            JqFormat.Spec propFormat = resolveFormatSpec(field, annGetter, annSetter,
                    classType, null, typeName,
                    "'" + name + "' of " + classType.getQualifiedName());
            Boolean propStringShape = resolveShapeFlag(field, null, typeName,
                    field.asType(), "'" + name + "' of " + classType.getQualifiedName());
            if (propStringShape == null) return null;
            if (propFormat == null
                    && (hasJsonbDateFormatPatternMarker(field)
                        || hasJsonbDateFormatPatternMarker(annGetter)
                        || hasJsonbDateFormatPatternMarker(annSetter)
                        || ((hasPatternMarker(field) || hasPatternMarker(annGetter)
                                || hasPatternMarker(annSetter))
                            && !isNumberTypeName(typeName)
                            && !isBooleanTypeName(typeName)))) return null;
            // @JsonFormat(shape=STRING) on accessors (issue #286): the first
            // format marker wins regardless of shape, mirroring the runtime
            // resolveShape order field-then-getter-then-setter.
            if (!propStringShape && !hasFormatMarker(field)) {
                for (Element shapeSource : new Element[] { annGetter, annSetter }) {
                    if (shapeSource == null || !hasFormatMarker(shapeSource)) continue;
                    Boolean mergedShape = resolveShapeFlag(shapeSource, null, typeName,
                            field.asType(), "'" + name + "' of " + classType.getQualifiedName());
                    if (mergedShape == null) return null;
                    propStringShape = mergedShape;
                    break;
                }
            }
            properties.add(new PropertyInfo(name, serName, typeName, jqExpr, ignored, jqField != null,
                    getterName, setterName, isPublic, inclusion, converterClass,
                    isRecordType(field.asType()), isMappedNestedType(field.asType()),
                    skipSer, skipDeser, reflectionHandle, isFinal, adapter, converterField,
                    propAliases, propFormat, propStringShape, inherited, propViews,
                    propSecureRoles));
        }

        // Generate the mapping class
        String packageName = mappingPackage;
        String classQualifiedName = classType.getQualifiedName().toString();

        String classSourceName;
        if (!packageName.isEmpty() && classQualifiedName.startsWith(packageName + ".")) {
            classSourceName = classQualifiedName.substring(packageName.length() + 1);
        } else {
            classSourceName = classQualifiedName;
        }
        String mappingClassName = classSourceName.replace('.', '_') + "_JqMapping";
        String qualifiedMappingName = packageName.isEmpty() ? mappingClassName : packageName + "." + mappingClassName;

        CreatorInfo pojoCreator = resolveCreatorInfo(classType, classSourceName, packageName,
                convFields, usedConvNames);
        if (pojoCreator == null && hasCreatorMarker(classType)) return null;
        var pojoViewsByJson = new java.util.HashMap<String, java.util.List<String>>();
        for (PropertyInfo property : properties) {
            if (property.views() != null) {
                pojoViewsByJson.put(property.jsonName(), property.views());
            }
        }
        pojoCreator = mergeCreatorViews(pojoCreator, pojoViewsByJson);
        BuilderInfo pojoBuilder = resolveBuilderInfo(classType, classSourceName, properties);
        if (pojoBuilder == null && hasBuilderMarker(classType)) return null;
        if (pojoCreator != null && pojoBuilder != null) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    classType.getQualifiedName()
                            + " declares both a creator and a builder: pick one construction strategy",
                    classType);
            return null;
        }
        List<String> pojoRequired = resolvePojoRequiredWires(classType, properties, propertyRequired,
                pojoCreator);
        if (pojoRequired == null) return null;
        JqOrder.Spec pojoOrder = orderSpecFor(classType, properties,
                PropertyInfo::name, PropertyInfo::jsonName);
        if (!validateOrderSpec(classType, properties, PropertyInfo::jsonName, pojoOrder)) return null;
        String source = MappingCodeGenerator.generateForClass(
                packageName, classSourceName, classQualifiedName, mappingClassName, properties,
                pojoAnyInfo, pojoCreator, pojoBuilder, pojoRequired, pojoOrder,
                pojoClassIgnored.deserIgnored(), pojoClassIgnored.ignoreUnknown(),
                this::isMappedTypeName, this::resolveEnumWires);

        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedMappingName, classType);
            try (PrintWriter writer = new PrintWriter(file.openWriter())) {
                writer.print(source);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write generated mapping: " + e.getMessage(), classType);
            return null;
        }
        // Record any private/cross-package POJO fields accessed via
        // Class.getDeclaredField(...) / findDeclaredField(...) in the
        // generated mapping's static initializer.
        boolean hasPojoDelegating = pojoCreator != null && pojoCreator.delegating();
        boolean hasBuilder = pojoBuilder != null;
        Set<String> creatorWires = new java.util.HashSet<>();
        if (pojoCreator != null && !pojoCreator.delegating()) {
            for (var p : pojoCreator.params()) {
                creatorWires.add(p.jsonName());
            }
        }
        String mappingBinary = packageName.isEmpty()
                ? mappingClassName : packageName + "." + mappingClassName;
        for (PropertyInfo prop : properties) {
            if (MappingCodeGenerator.needsFieldHandle(prop, hasPojoDelegating,
                    hasBuilder, creatorWires)) {
                String ownerBinary = fieldOwnerBinaryNames.getOrDefault(prop.name(),
                        processingEnv.getElementUtils().getBinaryName(classType).toString());
                nativeMetadata.recordPojoFieldHandle(mappingBinary, ownerBinary, prop.name());
            }
        }
        return mappingClassName;
    }

    /**
     * Generate a {@code JqMappingRegistry} class for a package that registers
     * all generated mappings in a single method call.
     */
    private void generateRegistry(String packageName, List<String> mappingClassNames) {
        String registryClassName = "JqMappingRegistry";
        String qualifiedName = packageName.isEmpty() ? registryClassName : packageName + "." + registryClassName;

        String source = MappingCodeGenerator.generateRegistry(packageName, mappingClassNames);

        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedName);
            try (PrintWriter writer = new PrintWriter(file.openWriter())) {
                writer.print(source);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write generated registry: " + e.getMessage());
        }
    }

    /** Resolve class-level @JqInclude, defaulting to "ALWAYS". */
    private String resolveClassInclusion(TypeElement type) {
        JqInclude classInclude = type.getAnnotation(JqInclude.class);
        if (classInclude != null) return classInclude.value().name();
        // Bridged @JsonInclude / @JsonbNillable defaults (mirror the reflection path)
        String bridged = bridgeInclusion(type);
        if (bridged != null) return bridged;
        bridged = jsonbClassInclusion(type);
        return bridged != null ? bridged : "ALWAYS";
    }

    /**
     * Bridged inclusion for a class or field: Jackson {@code @JsonInclude(value)}
     * maps 1:1 onto {@code JqInclude.Include} names; unmapped constants
     * ({@code NON_ABSENT}, {@code CUSTOM}, ...) mean "no opinion" (null),
     * mirroring the bridge. An absent {@code value} member (annotation default)
     * also yields null. JSON-B {@code @JsonbNillable} /
     * {@code @JsonbProperty(nillable)} follow when Jackson has no opinion.
     */
    private static String bridgeInclusion(Element element) {
        var mirror = mirrorOf(element, "com.fasterxml.jackson.annotation.JsonInclude");
        if (mirror != null) {
            var value = mirrorMember(mirror, "value");
            if (value != null) {
                String mapped = switch (value.getValue().toString()) {
                    case "ALWAYS", "NON_NULL", "NON_ABSENT", "NON_EMPTY", "NON_DEFAULT" ->
                        value.getValue().toString();
                    default -> null;
                };
                if (mapped != null) return mapped;
            }
        }
        return jsonbNillable(element);
    }

    /**
     * Bridged inclusion for a record component. {@code @JsonInclude} targets
     * fields (not components), so fall back to the same-named field's mirrors
     * (same fallback as the other Jackson mirrors), then the accessor —
     * generated models may carry it on getters only.
     */
    private static String bridgeInclusionForRecord(RecordComponentElement rc, TypeElement enclosing) {
        String direct = bridgeInclusion(rc);
        if (direct != null) return direct;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                String inclusion = bridgeInclusion(e);
                if (inclusion != null) return inclusion;
            }
        }
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.METHOD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                String inclusion = bridgeInclusion(e);
                if (inclusion != null) return inclusion;
            }
        }
        return null;
    }

    /**
     * Native {@code @JqAccess} direction (null when absent). Enum names align
     * with Jackson's, so downstream comparisons work unchanged (issue #113).
     */
    private static String nativeAccess(Element element) {
        JqAccess access = element.getAnnotation(JqAccess.class);
        return access != null ? access.value().name() : null;
    }

    /**
     * Read Jackson's {@code @JsonProperty(access)} without a Jackson dependency
     * (stringly-typed annotation mirrors). For record components, Jackson annotations
     * land on the field — fall back to the same-named field's mirrors.
     *
     * @return the access enum constant name ({@code WRITE_ONLY}/{@code READ_ONLY}/...), or null
     */
    private String resolveJacksonAccess(Element element, TypeElement enclosing) {
        String access = jacksonAccessFromMirrors(element.getAnnotationMirrors());
        if (access != null || !(element instanceof RecordComponentElement)) return access;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(element.getSimpleName())) {
                access = jacksonAccessFromMirrors(e.getAnnotationMirrors());
                if (access != null) return access;
            }
        }
        return null;
    }

    /** Extract the {@code access} value from a {@code @JsonProperty} mirror, if present. */
    private static String jacksonAccessFromMirrors(
            java.util.List<? extends javax.lang.model.element.AnnotationMirror> mirrors) {
        for (javax.lang.model.element.AnnotationMirror m : mirrors) {
            if (m.getAnnotationType().toString().equals("com.fasterxml.jackson.annotation.JsonProperty")) {
                for (var entry : m.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("access")) {
                        // Explicit AUTO is not a verdict (issue #286 review):
                        // the runtime resolveAccess skips AUTO and keeps
                        // reading accessors; returning null lets the
                        // accessor merge continue.
                        String value = entry.getValue().getValue().toString();
                        return "AUTO".equals(value) ? null : value;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Stringly-typed Jackson {@code @JsonAutoDetect} getter suppression (no Jackson dep),
     * walking the superclass chain so inherited annotations take effect.
     * Returns {@code {suppressGet, suppressIs}} for getter/isGetter visibility NONE.
     */
    private boolean[] jacksonGetterSuppression(TypeElement type) {
        boolean[] result = {false, false};
        for (TypeElement level = type; level != null; level = superclassOf(level)) {
            for (var mirror : level.getAnnotationMirrors()) {
                if (mirror.getAnnotationType().toString()
                        .equals("com.fasterxml.jackson.annotation.JsonAutoDetect")) {
                    for (var entry : mirror.getElementValues().entrySet()) {
                        String member = entry.getKey().getSimpleName().toString();
                        String value = entry.getValue().getValue().toString();
                        if (member.equals("getterVisibility") && value.equals("NONE")) result[0] = true;
                        if (member.equals("isGetterVisibility") && value.equals("NONE")) result[1] = true;
                    }
                    return result;
                }
            }
        }
        return result;
    }

    /**
     * Stringly-typed Jackson {@code @JsonIgnore} presence (no Jackson dep).
     * Respects explicit {@code value = false} (means NOT ignored).
     */
    private static boolean hasJacksonJsonIgnore(javax.lang.model.element.Element e) {
        return Boolean.TRUE.equals(jacksonJsonIgnoreFlag(e));
    }

    /**
     * Stringly-typed Jackson {@code @JsonIgnore} presence for a record
     * component (no Jackson dep). {@code @JsonIgnore} targets fields and
     * methods (not {@code RECORD_COMPONENT}), so check the component first and
     * fall back to the same-named backing field. Respects explicit
     * {@code value = false}.
     */
    private static boolean hasJacksonJsonIgnoreForRecord(RecordComponentElement rc, TypeElement enclosing) {
        Boolean direct = jacksonJsonIgnoreFlag(rc);
        if (direct != null) return direct;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                Boolean onField = jacksonJsonIgnoreFlag(e);
                if (onField != null) return onField;
            }
        }
        return false;
    }

    /** Tri-state check for {@code @JsonIgnore}: TRUE, FALSE ({@code value = false}), or null (absent). */
    private static Boolean jacksonJsonIgnoreFlag(javax.lang.model.element.Element e) {
        if (e == null) return null;
        for (var mirror : e.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonIgnore")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("value")) {
                        return Boolean.parseBoolean(entry.getValue().getValue().toString());
                    }
                }
                return Boolean.TRUE;
            }
        }
        return null;
    }

    /**
     * Class-level {@code @JsonIgnoreProperties} names resolved across the
     * hierarchy (issue #286): the deser set ({@code allowSetters} waives)
     * and the ser set ({@code allowGetters} waives), mirroring the runtime
     * bridge's directional resolution. Both-direction names are the
     * intersection.
     */
    private record ClassIgnored(java.util.Set<String> bothDirections,
                                java.util.Set<String> deserIgnored,
                                java.util.Set<String> serIgnored,
                                boolean ignoreUnknown) {
        static final ClassIgnored NONE = new ClassIgnored(java.util.Set.of(),
                java.util.Set.of(), java.util.Set.of(), false);
    }

    /**
     * Resolve class-level Jackson {@code @JsonIgnoreProperties} names across
     * {@code type}, its superclasses, and implemented interfaces (no Jackson dep).
     * {@code bothDirections} holds names where neither {@code allowGetters} nor
     * {@code allowSetters} is set; {@code deserIgnored} holds names where
     * {@code allowSetters} is not {@code true} (suppressed from any-setter
     * forwarding and strict unknown-key checks, issue #258).
     */
    private ClassIgnored resolveJacksonIgnoredProperties(TypeElement type) {
        java.util.Set<String> deser = null;
        java.util.Set<String> ser = null;
        boolean ignoreUnknown = false;
        var seen = new java.util.HashSet<String>();
        var queue = new java.util.ArrayDeque<TypeElement>();
        for (TypeElement t = type; t != null; t = superclassOf(t)) {
            queue.addLast(t);
        }
        while (!queue.isEmpty()) {
            TypeElement t = queue.removeFirst();
            if (!seen.add(t.getQualifiedName().toString())) continue;
            for (var mirror : t.getAnnotationMirrors()) {
                if (!mirror.getAnnotationType().toString()
                        .equals("com.fasterxml.jackson.annotation.JsonIgnoreProperties")) continue;
                boolean allowGetters = false;
                boolean allowSetters = false;
                java.util.List<String> names = null;
                for (var entry : mirror.getElementValues().entrySet()) {
                    String member = entry.getKey().getSimpleName().toString();
                    if (member.equals("ignoreUnknown")) {
                        if (Boolean.parseBoolean(entry.getValue().getValue().toString())) {
                            ignoreUnknown = true;
                        }
                    } else if (member.equals("allowGetters")) {
                        allowGetters = Boolean.parseBoolean(entry.getValue().getValue().toString());
                    } else if (member.equals("allowSetters")) {
                        allowSetters = Boolean.parseBoolean(entry.getValue().getValue().toString());
                    } else if (member.equals("value")) {
                        Object value = entry.getValue().getValue();
                        if (value instanceof java.util.List<?> items) {
                            names = new ArrayList<>(items.size());
                            for (Object item : items) {
                                Object itemValue = item instanceof javax.lang.model.element.AnnotationValue av
                                        ? av.getValue() : item;
                                if (itemValue instanceof String s) names.add(s);
                            }
                        } else if (value instanceof String s) {
                            names = List.of(s);
                        }
                    }
                }
                if (names != null && !names.isEmpty()) {
                    // Directional resolution (issue #286): allowSetters waives
                    // the deser direction, allowGetters the ser direction.
                    // Both-direction admission is computed after the walk as
                    // deser ∩ ser, so a name waived into each side by
                    // DIFFERENT annotations on the hierarchy still drops —
                    // per-annotation cohort checks miss that combination.
                    if (!allowSetters) {
                        if (deser == null) deser = new java.util.LinkedHashSet<>();
                        deser.addAll(names);
                    }
                    if (!allowGetters) {
                        if (ser == null) ser = new java.util.LinkedHashSet<>();
                        ser.addAll(names);
                    }
                }
            }
            for (javax.lang.model.type.TypeMirror iface : t.getInterfaces()) {
                if (iface.getKind() != javax.lang.model.type.TypeKind.DECLARED) continue;
                Element element = ((javax.lang.model.type.DeclaredType) iface).asElement();
                if (element instanceof TypeElement ite) queue.addLast(ite);
            }
        }
        if (deser == null && ser == null && !ignoreUnknown) return ClassIgnored.NONE;
        // Intersection admission (issue #286 review): the runtime's per-bridge
        // ClassLevelIgnore vote reads its own deser/ser pair — a name in both
        // sets is a full drop.
        java.util.Set<String> both = deser != null && ser != null
                ? new java.util.LinkedHashSet<>(deser) : java.util.Set.of();
        if (deser != null && ser != null) both.retainAll(ser);
        return new ClassIgnored(
                both,
                deser != null ? deser : java.util.Set.of(),
                ser != null ? ser : java.util.Set.of(),
                ignoreUnknown);
    }

    /**
     * Resolve {@code @JqConverter(value)} via annotation mirrors (issue #100).
     * Reading {@code annotation.value()} directly throws
     * {@code MirroredTypeException} when the converter class is compiled in the
     * same round (it has no {@code Class} object yet) — the normal case for
     * custom union converters. The mirror's {@code TypeMirror} works for both
     * same-round and already-compiled converters; {@code toString()} yields the
     * qualified name used in generated {@code new <name>()} expressions.
     *
     * @return the converter qualified name, or null when absent
     */
     static String resolveConverterClass(Element element) {
        javax.lang.model.type.TypeMirror tm = converterTypeMirror(element);
        return tm != null ? tm.toString() : null;
    }

    /**
     * The {@code @JqConverter} value as a {@code TypeMirror} (null when
     * absent). Works for same-round classes that have no {@code Class} object
     * yet, where reading the annotation value directly would throw.
     */
    private static javax.lang.model.type.TypeMirror converterTypeMirror(Element element) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("io.hyperfoil.tools.jjq.mapper.JqConverter")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("value")) {
                        Object value = entry.getValue().getValue();
                        if (value instanceof javax.lang.model.type.TypeMirror tm) {
                            return tm;
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * Resolve {@code @JqAdapter} policy methods on the field's declared type
     * for direct static emission (issue #120). Returns null when absent;
     * malformed adapters report a named error (the caller aborts when the
     * annotation is present but no descriptor comes back). Mirrors the runtime
     * lookup order: {@code (JqValue)} before {@code (String)} for
     * {@code from}, instance before static for {@code to}.
     *
     * @param annotated      the annotated field/component (error location)
     * @param fieldType      the declared field type (policy methods resolve against it)
     * @param mappingPackage the package of the generated mapping class (access rules)
     */
    private AdapterInfo resolveAdapterInfo(Element annotated,
            javax.lang.model.type.TypeMirror fieldType, String mappingPackage) {
        JqAdapter adapter = annotated.getAnnotation(JqAdapter.class);
        if (adapter == null) return null;
        String where = "'" + annotated.getSimpleName() + "'";
        if (hasMirrorAnnotation(annotated, "io.hyperfoil.tools.jjq.mapper.JqConverter")) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter and @JqConverter conflict on " + where
                            + ": delegate statically or convert, not both",
                    annotated);
            return null;
        }
        if (adapter.from().isEmpty() || adapter.to().isEmpty()) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + " must name both from and to methods",
                    annotated);
            return null;
        }
        Element ownerElement = processingEnv.getTypeUtils().asElement(fieldType);
        if (!(ownerElement instanceof TypeElement owner)
                || (owner.getKind() != ElementKind.CLASS
                    && owner.getKind() != ElementKind.RECORD
                    && owner.getKind() != ElementKind.ENUM)) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + " needs a reference-typed field of a concrete"
                            + " class, record, or enum (adapter methods resolve against "
                            + fieldType + "); use @JqConverter for other shapes",
                    annotated);
            return null;
        }
        String ownerPackage = processingEnv.getElementUtils().getPackageOf(owner)
                .getQualifiedName().toString();
        boolean samePackage = ownerPackage.equals(mappingPackage);
        javax.lang.model.element.ExecutableElement fromJq = null;
        javax.lang.model.element.ExecutableElement fromString = null;
        javax.lang.model.element.ExecutableElement toInstance = null;
        javax.lang.model.element.ExecutableElement toStatic = null;
        for (Element enclosed : owner.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) continue;
            var method = (javax.lang.model.element.ExecutableElement) enclosed;
            if (method.getSimpleName().contentEquals(adapter.from())
                    && method.getModifiers().contains(Modifier.STATIC)
                    && method.getParameters().size() == 1
                    && method.getReturnType().getKind()
                        != javax.lang.model.type.TypeKind.VOID) {
                String param = unannotatedTypeName(method.getParameters().get(0).asType());
                if (param.equals("io.hyperfoil.tools.jjq.value.JqValue") && fromJq == null) {
                    fromJq = method;
                } else if (param.equals("java.lang.String") && fromString == null) {
                    fromString = method;
                }
            }
            if (method.getSimpleName().contentEquals(adapter.to())) {
                if (!method.getModifiers().contains(Modifier.STATIC)
                        && method.getParameters().isEmpty()
                        && method.getReturnType().getKind()
                            != javax.lang.model.type.TypeKind.VOID
                        && toInstance == null) {
                    toInstance = method;
                } else if (method.getModifiers().contains(Modifier.STATIC)
                        && method.getParameters().size() == 1 && toStatic == null) {
                    toStatic = method;
                }
            }
        }
        if (fromJq == null && fromString == null) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + ": no suitable static '" + adapter.from()
                            + "' on " + owner.getQualifiedName()
                            + " (static (JqValue)->T or (String)->T)",
                    annotated);
            return null;
        }
        javax.lang.model.element.ExecutableElement from = fromJq != null ? fromJq : fromString;
        if (!isAssignableBoxed(from.getReturnType(), fieldType)) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + ": '" + adapter.from() + "' returns "
                            + from.getReturnType() + ", not assignable to " + fieldType,
                    annotated);
            return null;
        }
        javax.lang.model.element.ExecutableElement to = toInstance != null ? toInstance : toStatic;
        if (to == null) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + ": no suitable '" + adapter.to()
                            + "' on " + owner.getQualifiedName()
                            + " (instance ()->JqValue/String or static (T)->JqValue/String)",
                    annotated);
            return null;
        }
        String toReturn = unannotatedTypeName(to.getReturnType());
        boolean toStringForm;
        if (toReturn.equals("java.lang.String")) {
            toStringForm = true;
        } else if (isJqValueType(to.getReturnType())) {
            toStringForm = false;
        } else {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + ": '" + adapter.to()
                            + "' must return JqValue or String, not " + toReturn,
                    annotated);
            return null;
        }
        if (to == toStatic && !isAssignableBoxed(fieldType,
                to.getParameters().get(0).asType())) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "@JqAdapter on " + where + ": '" + adapter.to() + "' takes "
                            + to.getParameters().get(0).asType()
                            + ", not assignable from " + fieldType,
                    annotated);
            return null;
        }
        for (javax.lang.model.element.ExecutableElement m : new javax.lang.model.element.ExecutableElement[]{from, to}) {
            if (!isAccessibleFrom(m.getModifiers(), samePackage)) {
                processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                        "@JqAdapter on " + where + ": '" + m.getSimpleName()
                                + "' must be public"
                                + (samePackage ? "" : " (or non-private in " + mappingPackage + ")"),
                        annotated);
                return null;
            }
        }
        return new AdapterInfo(from.getSimpleName().toString(), from == fromString,
                to.getSimpleName().toString(), to == toStatic, toStringForm);
    }

    /** Assignability with a boxed-name fallback (Types.isAssignable may not box). */
    private boolean isAssignableBoxed(javax.lang.model.type.TypeMirror from,
            javax.lang.model.type.TypeMirror to) {
        if (processingEnv.getTypeUtils().isAssignable(from, to)) return true;
        return boxedName(from.toString()).equals(boxedName(to.toString()));
    }

    /** Normalize a type name for boxing-tolerant comparison. */
    private static String boxedName(String name) {
        return switch (name) {
            case "boolean" -> "java.lang.Boolean";
            case "byte" -> "java.lang.Byte";
            case "short" -> "java.lang.Short";
            case "int" -> "java.lang.Integer";
            case "long" -> "java.lang.Long";
            case "float" -> "java.lang.Float";
            case "double" -> "java.lang.Double";
            case "char" -> "java.lang.Character";
            default -> name;
        };
    }

    /** True when the type is JqValue or a subtype of it. */
    private boolean isJqValueType(javax.lang.model.type.TypeMirror type) {
        TypeElement jqValue =
                processingEnv.getElementUtils().getTypeElement("io.hyperfoil.tools.jjq.value.JqValue");
        return jqValue != null && processingEnv.getTypeUtils().isAssignable(type, jqValue.asType());
    }

    /**
     * Fail the build with a named error when a {@code @JqConverter} class
     * cannot be instantiated in generated code (issue #110): not a concrete
     * class, a non-static nested class (no outer instance to construct with),
     * or no accessible no-arg constructor. Generated code shares the mapping's
     * package, so same-package non-private suffices while cross-package needs
     * public. A converter that cannot be constructed is a programming error;
     * failing at compile time beats the native runtime warning.
     *
     * @param annotated      the annotated field/component (error location)
     * @param mappingPackage the package of the generated mapping class
     * @return true when valid (an error is already reported otherwise)
     */
    private boolean validateConverter(Element annotated, String mappingPackage) {
        javax.lang.model.type.TypeMirror tm = converterTypeMirror(annotated);
        if (tm == null) return true;
        String name = tm.toString();
        Element element = processingEnv.getTypeUtils().asElement(tm);
        if (!(element instanceof TypeElement converter)
                || converter.getKind() != ElementKind.CLASS
                || converter.getModifiers().contains(Modifier.ABSTRACT)) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "Converter " + name + " must be a concrete class", annotated);
            return false;
        }
        Element enclosing = converter.getEnclosingElement();
        if ((enclosing.getKind() == ElementKind.CLASS || enclosing.getKind() == ElementKind.RECORD)
                && !converter.getModifiers().contains(Modifier.STATIC)) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "Converter " + name + " must be a top-level or static nested class", annotated);
            return false;
        }
        String converterPackage = processingEnv.getElementUtils().getPackageOf(converter)
                .getQualifiedName().toString();
        boolean samePackage = converterPackage.equals(mappingPackage);
        boolean hasAccessibleDefault = false;
        boolean hasDeclaredCtor = false;
        for (Element enclosed : converter.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.CONSTRUCTOR) continue;
            hasDeclaredCtor = true;
            var ctor = (javax.lang.model.element.ExecutableElement) enclosed;
            if (ctor.getParameters().isEmpty()
                    && isAccessibleFrom(ctor.getModifiers(), samePackage)) {
                hasAccessibleDefault = true;
                break;
            }
        }
        if (!hasDeclaredCtor) {
            // Implicit default constructor: same access as the class itself
            hasAccessibleDefault = isAccessibleFrom(converter.getModifiers(), samePackage);
        }
        if (!hasAccessibleDefault) {
            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                    "Converter " + name + " must have an accessible no-arg constructor", annotated);
            return false;
        }
        return true;
    }

    /** Public, or non-private within the same package. */
    private static boolean isAccessibleFrom(java.util.Set<Modifier> modifiers, boolean samePackage) {
        if (modifiers.contains(Modifier.PUBLIC)) return true;
        if (modifiers.contains(Modifier.PRIVATE)) return false;
        return samePackage;
    }

    private static final String JSONB_PROPERTY =
            "jakarta.json.bind.annotation.JsonbProperty";
    private static final String JSONB_NILLABLE =
            "jakarta.json.bind.annotation.JsonbNillable";
    private static final String JSONB_TRANSIENT =
            "jakarta.json.bind.annotation.JsonbTransient";
    private static final String JSONB_DATE_FORMAT =
            "jakarta.json.bind.annotation.JsonbDateFormat";
    private static final String JSONB_PROPERTY_ORDER =
            "jakarta.json.bind.annotation.JsonbPropertyOrder";
    private static final String JSONB_TYPE_ADAPTER =
            "jakarta.json.bind.annotation.JsonbTypeAdapter";
    private static final String JSONB_NUMBER_FORMAT =
            "jakarta.json.bind.annotation.JsonbNumberFormat";
    private static final String JSONB_VISIBILITY =
            "jakarta.json.bind.annotation.JsonbVisibility";
    private static final String JSONB_TYPE_INFO =
            "jakarta.json.bind.annotation.JsonbTypeInfo";
    private int helperCounter;

    /**
     * Bridge rename for a field: {@code @JsonProperty} first, then
     * {@code @JsonbProperty} (issue #103). Mirrors the bridge precedence of
     * the reflection path for the default bridge set.
     *
     * @return the wire name, or null when no bridge renames the field
     */
    private static String bridgeRename(Element element) {
        String name = renameFromMirrors(element.getAnnotationMirrors(),
                "com.fasterxml.jackson.annotation.JsonProperty");
        if (name != null) return name;
        return renameFromMirrors(element.getAnnotationMirrors(), JSONB_PROPERTY);
    }

    /** Find one annotation mirror by fully-qualified annotation type name. */
    private static javax.lang.model.element.AnnotationMirror mirrorOf(
            Element element, String annotationName) {
        if (element == null) return null;
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString().equals(annotationName)) return mirror;
        }
        return null;
    }

    /** Read one member's value from a mirror, or null when not explicitly set. */
    private static javax.lang.model.element.AnnotationValue mirrorMember(
            javax.lang.model.element.AnnotationMirror mirror, String member) {
        if (mirror == null) return null;
        for (var entry : mirror.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(member)) return entry.getValue();
        }
        return null;
    }

    private static String mirrorString(javax.lang.model.element.AnnotationMirror mirror,
            String member, String defaultValue) {
        javax.lang.model.element.AnnotationValue value = mirrorMember(mirror, member);
        if (value == null) return defaultValue;
        Object raw = value.getValue();
        return raw instanceof String s ? s : defaultValue;
    }

    private static Boolean mirrorBoolean(javax.lang.model.element.AnnotationMirror mirror,
            String member, boolean defaultValue) {
        javax.lang.model.element.AnnotationValue value = mirrorMember(mirror, member);
        if (value == null) return defaultValue;
        Object raw = value.getValue();
        return raw instanceof Boolean b ? b : defaultValue;
    }

    private static List<String> mirrorStringList(javax.lang.model.element.AnnotationMirror mirror,
            String member) {
        javax.lang.model.element.AnnotationValue value = mirrorMember(mirror, member);
        if (value == null) return List.of();
        Object raw = value.getValue();
        if (raw instanceof List<?> items) {
            List<String> out = new ArrayList<>(items.size());
            for (Object item : items) {
                Object itemValue = item instanceof javax.lang.model.element.AnnotationValue av
                        ? av.getValue() : item;
                if (itemValue instanceof String s) out.add(s);
            }
            return out;
        }
        if (raw instanceof String s) return List.of(s);
        return List.of();
    }

    private static List<? extends javax.lang.model.element.AnnotationMirror> mirrorNestedAnnotations(
            javax.lang.model.element.AnnotationMirror mirror, String member) {
        javax.lang.model.element.AnnotationValue value = mirrorMember(mirror, member);
        if (value == null) return List.of();
        Object raw = value.getValue();
        if (!(raw instanceof List<?> items)) return List.of();
        List<javax.lang.model.element.AnnotationMirror> out = new ArrayList<>(items.size());
        for (Object item : items) {
            Object itemValue = item instanceof javax.lang.model.element.AnnotationValue av
                    ? av.getValue() : item;
            if (itemValue instanceof javax.lang.model.element.AnnotationMirror am) out.add(am);
        }
        return out;
    }

    private static boolean hasJsonbTransient(Element element) {
        return mirrorOf(element, JSONB_TRANSIENT) != null;
    }

    /** Bare annotations that opt a non-public accessorless field into mapping. */
    private static boolean hasExplicitPropertyAnnotation(Element... elements) {
        for (Element element : elements) {
            if (element == null) continue;
            if (mirrorOf(element, "com.fasterxml.jackson.annotation.JsonProperty") != null) return true;
            if (mirrorOf(element, JSONB_PROPERTY) != null) return true;
        }
        return false;
    }

    private static Element recordBackingField(TypeElement enclosing, RecordComponentElement rc) {
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                return e;
            }
        }
        return null;
    }

    private static Element recordAccessorMethod(TypeElement enclosing, RecordComponentElement rc) {
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.METHOD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())
                    && e instanceof javax.lang.model.element.ExecutableElement exec
                    && exec.getParameters().isEmpty()) {
                return e;
            }
        }
        return null;
    }

    private static boolean hasJsonbTransientForRecord(RecordComponentElement rc,
            TypeElement enclosing) {
        return hasJsonbTransient(rc)
                || hasJsonbTransient(recordBackingField(enclosing, rc));
    }

    private static boolean recordAccessorTransient(TypeElement enclosing,
            RecordComponentElement rc) {
        return hasJsonbTransient(recordAccessorMethod(enclosing, rc));
    }

    /** JSON-B nillable value on one element ({@code @JsonbNillable} wins over {@code @JsonbProperty}). */
    private static String jsonbNillable(Element element) {
        var nillable = mirrorOf(element, JSONB_NILLABLE);
        if (nillable != null) {
            boolean value = Boolean.TRUE.equals(mirrorBoolean(nillable, "value", true));
            return value ? "ALWAYS" : "NON_NULL";
        }
        var property = mirrorOf(element, JSONB_PROPERTY);
        if (property != null
                && Boolean.TRUE.equals(mirrorBoolean(property, "nillable", false))) {
            return "ALWAYS";
        }
        return null;
    }

    /** Type hierarchy matching the runtime bridge: classes, then interfaces BFS. */
    private static List<TypeElement> hierarchyWithInterfaces(TypeElement type) {
        List<TypeElement> classes = new ArrayList<>();
        for (TypeElement level = type; level != null; level = superclassOf(level)) {
            classes.add(level);
        }
        List<TypeElement> out = new ArrayList<>(classes);
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<TypeElement> queue = new java.util.ArrayDeque<>();
        for (TypeElement level : classes) {
            for (TypeMirror iface : level.getInterfaces()) {
                Element element = processingEnvironmentAsElement(iface);
                if (element instanceof TypeElement ifaceType
                        && seen.add(ifaceType.getQualifiedName().toString())) {
                    queue.add(ifaceType);
                }
            }
        }
        while (!queue.isEmpty()) {
            TypeElement iface = queue.removeFirst();
            out.add(iface);
            for (TypeMirror parent : iface.getInterfaces()) {
                Element element = processingEnvironmentAsElement(parent);
                if (element instanceof TypeElement parentType
                        && seen.add(parentType.getQualifiedName().toString())) {
                    queue.add(parentType);
                }
            }
        }
        return out;
    }

    /** Helper for static hierarchy walking without exposing processingEnv. */
    private static Element processingEnvironmentAsElement(TypeMirror type) {
        if (type.getKind() != javax.lang.model.type.TypeKind.DECLARED) return null;
        return ((DeclaredType) type).asElement();
    }

    /** Class-level JSON-B nillable: nearest superclass, interfaces, then package. */
    private String jsonbClassInclusion(TypeElement type) {
        for (TypeElement level : hierarchyWithInterfaces(type)) {
            String inclusion = jsonbNillable(level);
            if (inclusion != null) return inclusion;
        }
        javax.lang.model.element.PackageElement pkg = processingEnv.getElementUtils()
                .getPackageOf(type);
        return pkg == null ? null : jsonbNillable(pkg);
    }

    private static TypeMirror jsonbTypeAdapterMirror(Element element) {
        if (element == null) return null;
        return jsonbTypeAdapterMirrorFrom(mirrorOf(element, JSONB_TYPE_ADAPTER));
    }

    private static TypeMirror jsonbTypeAdapterMirrorFrom(
            javax.lang.model.element.AnnotationMirror mirror) {
        if (mirror == null) return null;
        var value = mirrorMember(mirror, "value");
        if (value == null) return null;
        Object raw = value.getValue();
        return raw instanceof TypeMirror type ? type : null;
    }

    private static String[] jsonbNumberFormatMirror(Element element) {
        if (element == null) return null;
        var mirror = mirrorOf(element, JSONB_NUMBER_FORMAT);
        if (mirror == null) return null;
        String pattern = mirrorString(mirror, "value", "");
        if (pattern == null || pattern.equals("##default")) pattern = "";
        String locale = mirrorString(mirror, "locale", "##default");
        if (locale == null || locale.equals("##default")) locale = "";
        return new String[]{pattern, locale};
    }

    /** Class/interface/package-level JSON-B type adapter applicable to a mapped type. */
    private TypeMirror typeLevelJsonbAdapter(TypeElement type) {
        for (TypeElement level : hierarchyWithInterfaces(type)) {
            TypeMirror adapter = jsonbTypeAdapterMirror(level);
            if (adapter != null) return adapter;
        }
        javax.lang.model.element.PackageElement pkg = processingEnv.getElementUtils()
                .getPackageOf(type);
        if (pkg == null) return null;
        TypeMirror adapter = jsonbTypeAdapterMirror(pkg);
        return adapter != null && jsonbAdapterApplies(adapter, type.asType()) ? adapter : null;
    }

    /** Generate a Mapping that delegates the whole type to a JsonbAdapter helper. */
    private String generateJsonbTypeAdapterMapping(TypeElement type, TypeMirror adapterType) {
        String packageName = processingEnv.getElementUtils().getPackageOf(type)
                .getQualifiedName().toString();
        String qualifiedName = type.getQualifiedName().toString();
        String sourceName = !packageName.isEmpty() && qualifiedName.startsWith(packageName + ".")
                ? qualifiedName.substring(packageName.length() + 1) : qualifiedName;
        String mappingClassName = sourceName.replace('.', '_') + "_JqMapping";
        String qualifiedMappingName = packageName.isEmpty()
                ? mappingClassName : packageName + "." + mappingClassName;
        String helper = generateJsonbAdapterHelper(type, adapterType, type.asType(),
                packageName, qualifiedName, type);
        if (helper == null || helper.isEmpty()) return null;
        String packageDecl = packageName.isEmpty() ? "" : "package " + packageName + ";\n\n";
        String source = packageDecl
                + "import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;\n"
                + "import io.hyperfoil.tools.jjq.mapper.JqMapper;\n"
                + "import io.hyperfoil.tools.jjq.value.JqValue;\n\n"
                + "/**\n"
                + " * Generated JSON-B type-adapter mapping for {@link " + qualifiedName + "}.\n"
                + " * Do not edit — regenerated by jjq-mapper-processor.\n"
                + " */\n"
                + "public final class " + mappingClassName
                + " extends GeneratedMapping<" + sourceName + "> {\n\n"
                + "    private static final io.hyperfoil.tools.jjq.mapper.ValueConverter<java.lang.Object> CONV = new "
                + helper + "();\n\n"
                + "    @Override\n"
                + "    public " + sourceName + " fromJqValue(JqValue input, JqMapper mapper) {\n"
                + "        return (" + sourceName + ") CONV.fromJqValue(input, mapper);\n"
                + "    }\n\n"
                + "    @Override\n"
                + "    public JqValue toJqValue(" + sourceName + " instance, JqMapper mapper) {\n"
                + "        return CONV.toJqValue(instance, mapper);\n"
                + "    }\n\n"
                + "    @Override\n"
                + "    public Class<" + sourceName + "> type() {\n"
                + "        return " + sourceName + ".class;\n"
                + "    }\n"
                + "}\n";
        try {
            JavaFileObject file = processingEnv.getFiler()
                    .createSourceFile(qualifiedMappingName, type);
            try (PrintWriter writer = new PrintWriter(file.openWriter())) {
                writer.print(source);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write generated mapping: " + e.getMessage(), type);
            return null;
        }
        return mappingClassName;
    }

    private TypeMirror findTypeLevelJsonbAdapter(TypeMirror fieldType) {
        Element element = processingEnv.getTypeUtils().asElement(fieldType);
        if (!(element instanceof TypeElement type)) return null;
        for (TypeElement level : hierarchyWithInterfaces(type)) {
            TypeMirror adapter = jsonbTypeAdapterMirror(level);
            if (adapter != null) return adapter;
        }
        javax.lang.model.element.PackageElement pkg = processingEnv.getElementUtils()
                .getPackageOf(type);
        if (pkg == null) return null;
        TypeMirror packageAdapter = jsonbTypeAdapterMirror(pkg);
        if (packageAdapter == null || !jsonbAdapterApplies(packageAdapter, fieldType)) {
            return null;
        }
        return packageAdapter;
    }

    /** True when a JsonbAdapter's Original type is assignable from the candidate type. */
    private boolean jsonbAdapterApplies(TypeMirror adapterType, TypeMirror candidateType) {
        TypeMirror[] types = resolveJsonbAdapterTypes(adapterType, new java.util.HashSet<>());
        if (types == null) return false;
        return isAssignableBoxed(candidateType, types[0]);
    }

    private String[] findJsonbNumberFormatClass(TypeElement owner) {
        for (TypeElement level = owner; level != null; level = superclassOf(level)) {
            String[] format = jsonbNumberFormatMirror(level);
            if (format != null) return format;
        }
        javax.lang.model.element.PackageElement pkg = processingEnv.getElementUtils()
                .getPackageOf(owner);
        return pkg == null ? null : jsonbNumberFormatMirror(pkg);
    }

    /**
     * Resolve a bridge converter helper class (JSON-B {@code @JsonbTypeAdapter}
     * or {@code @JsonbNumberFormat}) for a generated mapping field. Returns
     * null when no bridge adapter/format applies; an empty string signals a
     * diagnostic was already reported (the caller aborts generation).
     */
    private String resolveBridgeConverterClass(TypeElement mappingType, Element[] sources,
            Element errorElement, TypeElement owner, TypeMirror fieldType,
            String mappingPackage, String fieldDesc) {
        TypeMirror adapterType = null;
        for (Element source : sources) {
            if (source == null) continue;
            adapterType = jsonbTypeAdapterMirror(source);
            if (adapterType != null) break;
        }
        if (adapterType == null) adapterType = findTypeLevelJsonbAdapter(fieldType);
        if (adapterType != null) {
            return generateJsonbAdapterHelper(mappingType, adapterType, fieldType,
                    mappingPackage, fieldDesc, errorElement);
        }
        String[] format = null;
        for (Element source : sources) {
            if (source == null) continue;
            format = jsonbNumberFormatMirror(source);
            if (format != null) break;
        }
        String fieldTypeName = unannotatedTypeName(fieldType);
        if (format == null && owner != null && isNumberTypeName(fieldTypeName)) {
            format = findJsonbNumberFormatClass(owner);
        }
        if (format != null) {
            if (!isNumberTypeName(fieldTypeName)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JsonbNumberFormat on '" + fieldDesc + "': patterns need a numeric type",
                        errorElement);
                return "";
            }
            return generateJsonbNumberFormatHelper(mappingType, fieldType, format[0], format[1],
                    mappingPackage, fieldDesc, errorElement);
        }
        return null;
    }

    private String helperSimpleName(TypeElement mappingType, String tag) {
        String qualified = mappingType.getQualifiedName().toString();
        String pkg = enclosingPackageName(mappingType);
        String source = !pkg.isEmpty() && qualified.startsWith(pkg + ".")
                ? qualified.substring(pkg.length() + 1) : qualified;
        String stem = source.replace('.', '_').replace('$', '_');
        return stem + "_JqJsonb" + tag + (++helperCounter);
    }

    private boolean writeHelperSource(String qualifiedName, String source, Element origin) {
        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedName, origin);
            try (PrintWriter writer = new PrintWriter(file.openWriter())) {
                writer.print(source);
            }
            return true;
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write JSON-B converter helper: " + e.getMessage(), origin);
            return false;
        }
    }

    private TypeMirror[] resolveJsonbAdapterTypes(TypeMirror adapterType, Set<String> seen) {
        if (!(adapterType instanceof DeclaredType declared)) return null;
        Element element = declared.asElement();
        if (!(element instanceof TypeElement type)) return null;
        String rawName = type.getQualifiedName().toString();
        if (!seen.add(rawName + declared.getTypeArguments())) return null;
        if (rawName.equals("jakarta.json.bind.adapter.JsonbAdapter")) {
            List<? extends TypeMirror> args = declared.getTypeArguments();
            if (args.size() != 2
                    || !isConcreteAdapterType(args.get(0))
                    || !isConcreteAdapterType(args.get(1))) {
                return null;
            }
            return new TypeMirror[]{args.get(0), args.get(1)};
        }
        for (TypeMirror supertype : processingEnv.getTypeUtils().directSupertypes(declared)) {
            TypeMirror[] found = resolveJsonbAdapterTypes(supertype, seen);
            if (found != null) return found;
        }
        return null;
    }

    /** Concrete adapter type argument: no type variables, wildcards or unresolved types. */
    private static boolean isConcreteAdapterType(TypeMirror type) {
        if (type == null) return false;
        return switch (type.getKind()) {
            case DECLARED -> {
                for (TypeMirror arg : ((DeclaredType) type).getTypeArguments()) {
                    if (!isConcreteAdapterType(arg)) yield false;
                }
                yield true;
            }
            case ARRAY -> isConcreteAdapterType(((ArrayType) type).getComponentType());
            case TYPEVAR, WILDCARD, ERROR, NONE, NULL, EXECUTABLE, PACKAGE, MODULE -> false;
            default -> true;
        };
    }

    private static String escapeJavaString(String value) {
        if (value == null) return "";
        var sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private String generateJsonbAdapterHelper(TypeElement mappingType, TypeMirror adapterType,
            TypeMirror fieldType, String mappingPackage, String fieldDesc, Element errorElement) {
        TypeMirror[] types = resolveJsonbAdapterTypes(adapterType, new java.util.HashSet<>());
        if (types == null) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter "
                            + unannotatedTypeName(adapterType)
                            + " must declare concrete JsonbAdapter<Original, Adapted> type arguments",
                    errorElement);
            return "";
        }
        TypeElement adapterElement = (TypeElement) processingEnv.getTypeUtils()
                .asElement(adapterType);
        if (adapterElement == null) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': cannot resolve adapter type",
                    errorElement);
            return "";
        }
        if (!validateJsonbAdapter(adapterElement, mappingPackage, fieldDesc, errorElement)) {
            return "";
        }
        String adapterSource = unannotatedTypeName(adapterType);
        String originalSource = unannotatedTypeName(types[0]);
        String adaptedSource = unannotatedTypeName(types[1]);
        String adaptedRaw = processingEnv.getTypeUtils().erasure(types[1]).toString();
        if (!isAssignableBoxed(fieldType, types[0])) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter Original type "
                            + originalSource + " does not match " + fieldType,
                    errorElement);
            return "";
        }
        String simple = helperSimpleName(mappingType, "Adapter");
        String qualified = mappingPackage.isEmpty() ? simple : mappingPackage + "." + simple;
        String packageDecl = mappingPackage.isEmpty() ? "" : "package " + mappingPackage + ";\n\n";
        String source = packageDecl
                + "public final class " + simple
                + " implements io.hyperfoil.tools.jjq.mapper.ValueConverter<java.lang.Object> {\n"
                + "    private static final " + adapterSource + " _ADAPTER = new " + adapterSource + "();\n"
                + "    private static final java.lang.reflect.Type _ADAPTED_TYPE = "
                + "new io.hyperfoil.tools.jjq.mapper.TypeToken<" + adaptedSource + ">(){}.getType();\n"
                + "    private static final java.lang.Class<?> _ADAPTED_CLASS = " + adaptedRaw + ".class;\n"
                + "    private static final io.hyperfoil.tools.jjq.mapper.TypeConverter.Kind _ADAPTED_KIND = "
                + "io.hyperfoil.tools.jjq.mapper.TypeConverter.resolveKind(_ADAPTED_CLASS, _ADAPTED_TYPE);\n"
                + "    @Override public java.lang.Object fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value) {\n"
                + "        return fromJqValue(value, null);\n"
                + "    }\n"
                + "    @Override public java.lang.Object fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value, "
                + "io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {\n"
                + "        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;\n"
                + "        java.lang.Object adapted = io.hyperfoil.tools.jjq.mapper.TypeConverter.convert("
                + "value, _ADAPTED_KIND, _ADAPTED_CLASS, _ADAPTED_TYPE, mapper);\n"
                + "        try {\n"
                + "            return _ADAPTER.adaptFromJson((" + adaptedSource + ") adapted);\n"
                + "        } catch (RuntimeException e) {\n"
                + "            throw e;\n"
                + "        } catch (Exception e) {\n"
                + "            throw new io.hyperfoil.tools.jjq.mapper.JqMapperException("
                + "\"JsonbAdapter adaptFromJson failed: \" + e.getMessage(), e);\n"
                + "        }\n"
                + "    }\n"
                + "    @Override public io.hyperfoil.tools.jjq.value.JqValue toJqValue(java.lang.Object value) {\n"
                + "        return toJqValue(value, null);\n"
                + "    }\n"
                + "    @Override public io.hyperfoil.tools.jjq.value.JqValue toJqValue(java.lang.Object value, "
                + "io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {\n"
                + "        if (value == null) return io.hyperfoil.tools.jjq.value.JqNull.NULL;\n"
                + "        try {\n"
                + "            " + adaptedSource + " adapted = _ADAPTER.adaptToJson((" + originalSource + ") value);\n"
                + "            return io.hyperfoil.tools.jjq.mapper.TypeConverter.toJqValue(adapted, mapper);\n"
                + "        } catch (RuntimeException e) {\n"
                + "            throw e;\n"
                + "        } catch (Exception e) {\n"
                + "            throw new io.hyperfoil.tools.jjq.mapper.JqMapperException("
                + "\"JsonbAdapter adaptToJson failed: \" + e.getMessage(), e);\n"
                + "        }\n"
                + "    }\n"
                + "}\n";
        if (!writeHelperSource(qualified, source, errorElement)) return "";
        return simple;
    }

    private boolean validateJsonbAdapter(TypeElement adapter, String mappingPackage,
            String fieldDesc, Element errorElement) {
        if (adapter.getKind() != ElementKind.CLASS
                || adapter.getModifiers().contains(Modifier.ABSTRACT)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter "
                            + adapter.getQualifiedName() + " must be a concrete class",
                    errorElement);
            return false;
        }
        Element enclosing = adapter.getEnclosingElement();
        if (enclosing instanceof TypeElement
                && !adapter.getModifiers().contains(Modifier.STATIC)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter "
                            + adapter.getQualifiedName()
                            + " must be a top-level or static nested class",
                    errorElement);
            return false;
        }
        String adapterPackage = enclosingPackageName(adapter);
        boolean samePackage = adapterPackage.equals(mappingPackage);
        if (!isAccessibleFrom(adapter.getModifiers(), samePackage)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter "
                            + adapter.getQualifiedName() + " must be public"
                            + (samePackage ? "" : " or in " + mappingPackage),
                    errorElement);
            return false;
        }
        boolean hasDeclaredCtor = false;
        boolean hasAccessibleDefault = false;
        for (Element enclosed : adapter.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.CONSTRUCTOR) continue;
            hasDeclaredCtor = true;
            var ctor = (ExecutableElement) enclosed;
            if (ctor.getParameters().isEmpty()
                    && isAccessibleFrom(ctor.getModifiers(), samePackage)) {
                hasAccessibleDefault = true;
                break;
            }
        }
        if (!hasDeclaredCtor) {
            hasAccessibleDefault = isAccessibleFrom(adapter.getModifiers(), samePackage);
        }
        if (!hasAccessibleDefault) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbTypeAdapter on '" + fieldDesc + "': adapter "
                            + adapter.getQualifiedName()
                            + " must have an accessible no-arg constructor",
                    errorElement);
            return false;
        }
        return true;
    }

    private String generateJsonbNumberFormatHelper(TypeElement mappingType, TypeMirror fieldType,
            String pattern, String locale, String mappingPackage, String fieldDesc,
            Element errorElement) {
        String typeName = unannotatedTypeName(fieldType);
        try {
            io.hyperfoil.tools.jjq.mapper.NumberFormatConverter.validate(pattern, locale);
        } catch (RuntimeException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbNumberFormat on '" + fieldDesc + "': invalid pattern or locale ("
                            + e.getMessage() + ")",
                    errorElement);
            return "";
        }
        String simple = helperSimpleName(mappingType, "Number");
        String qualified = mappingPackage.isEmpty() ? simple : mappingPackage + "." + simple;
        String packageDecl = mappingPackage.isEmpty() ? "" : "package " + mappingPackage + ";\n\n";
        String source = packageDecl
                + "public final class " + simple
                + " implements io.hyperfoil.tools.jjq.mapper.ValueConverter<java.lang.Object> {\n"
                + "    private final io.hyperfoil.tools.jjq.mapper.NumberFormatConverter _delegate = "
                + "new io.hyperfoil.tools.jjq.mapper.NumberFormatConverter("
                + typeName + ".class, \"" + escapeJavaString(pattern) + "\", \""
                + escapeJavaString(locale) + "\");\n"
                + "    @Override public java.lang.Object fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value) {\n"
                + "        return _delegate.fromJqValue(value);\n"
                + "    }\n"
                + "    @Override public java.lang.Object fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value, "
                + "io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {\n"
                + "        return _delegate.fromJqValue(value, mapper);\n"
                + "    }\n"
                + "    @Override public io.hyperfoil.tools.jjq.value.JqValue toJqValue(java.lang.Object value) {\n"
                + "        return _delegate.toJqValue(value);\n"
                + "    }\n"
                + "    @Override public io.hyperfoil.tools.jjq.value.JqValue toJqValue(java.lang.Object value, "
                + "io.hyperfoil.tools.jjq.mapper.JqMapper mapper) {\n"
                + "        return _delegate.toJqValue(value, mapper);\n"
                + "    }\n"
                + "}\n";
        if (!writeHelperSource(qualified, source, errorElement)) return "";
        return simple;
    }

    private static final String SECURE_FIELD_ANNOTATION =
            "io.hyperfoil.tools.jjq.quarkus.SecureField";

    /**
     * Role metadata declared by the element or one of its accessors
     * (issue #296). Null means unguarded; an empty list is an explicit
     * {@code rolesAllowed = {}} and must fail closed at runtime.
     */
    private static java.util.List<String> resolveSecureRoles(Element element, Element... accessors) {
        java.util.List<String> roles = secureRolesFromMirrors(element.getAnnotationMirrors());
        if (roles != null) return roles;
        for (Element accessor : accessors) {
            if (accessor == null) continue;
            roles = secureRolesFromMirrors(accessor.getAnnotationMirrors());
            if (roles != null) return roles;
        }
        return null;
    }

    /** Record components may carry the marker on the component, field, or accessor. */
    private static java.util.List<String> resolveRecordSecureRoles(RecordComponentElement rc,
            TypeElement enclosing) {
        java.util.List<String> roles = secureRolesFromMirrors(rc.getAnnotationMirrors());
        if (roles != null) return roles;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                roles = secureRolesFromMirrors(e.getAnnotationMirrors());
                if (roles != null) return roles;
            }
        }
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.METHOD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())
                    && e instanceof ExecutableElement method
                    && method.getParameters().isEmpty()) {
                roles = secureRolesFromMirrors(e.getAnnotationMirrors());
                if (roles != null) return roles;
            }
        }
        return null;
    }

    /** Read {@code @SecureField.rolesAllowed()} from mirrors without loading the class. */
    private static java.util.List<String> secureRolesFromMirrors(
            java.util.List<? extends javax.lang.model.element.AnnotationMirror> mirrors) {
        for (var mirror : mirrors) {
            if (!mirror.getAnnotationType().toString().equals(SECURE_FIELD_ANNOTATION)) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (!entry.getKey().getSimpleName().contentEquals("rolesAllowed")) continue;
                Object raw = entry.getValue().getValue();
                if (raw instanceof java.util.List<?> values) {
                    var roles = new java.util.ArrayList<String>(values.size());
                    for (Object value : values) {
                        roles.add((String) ((javax.lang.model.element.AnnotationValue) value)
                                .getValue());
                    }
                    return java.util.List.copyOf(roles);
                }
            }
            return java.util.List.of();
        }
        return null;
    }

    private static final String JQ_VIEW_ANNOTATION =
            "io.hyperfoil.tools.jjq.mapper.JqView";
    private static final String JSON_VIEW_ANNOTATION =
            "com.fasterxml.jackson.annotation.JsonView";

    /**
     * View classes declared by the element or one of its accessors
     * (issue #297); null means "unannotated", an empty list means an
     * explicit annotation with no view classes.
     */
    private static java.util.List<String> resolveViews(Element element, Element... accessors) {
        java.util.List<String> views = viewsFromMirrors(element.getAnnotationMirrors());
        if (views != null) return views;
        for (Element accessor : accessors) {
            if (accessor == null) continue;
            views = viewsFromMirrors(accessor.getAnnotationMirrors());
            if (views != null) return views;
        }
        return null;
    }

    /** Record components may carry the marker on the component or backing field. */
    private static java.util.List<String> resolveRecordViews(RecordComponentElement rc,
            TypeElement enclosing) {
        java.util.List<String> views = viewsFromMirrors(rc.getAnnotationMirrors());
        if (views != null) return views;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                views = viewsFromMirrors(e.getAnnotationMirrors());
                if (views != null) return views;
            }
        }
        // An explicit accessor override (record components propagate to the
        // field, but generated code may annotate the accessor itself).
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.METHOD
                    && e.getSimpleName().contentEquals(rc.getSimpleName())
                    && e instanceof javax.lang.model.element.ExecutableElement method
                    && method.getParameters().isEmpty()) {
                views = viewsFromMirrors(e.getAnnotationMirrors());
                if (views != null) return views;
            }
        }
        return null;
    }

    /** Whether generated code can reference every declared view class. */
    private boolean viewsAccessible(java.util.List<String> views, String mappingPackage) {
        if (views == null) return true;
        for (String view : views) {
            TypeElement element = processingEnv.getElementUtils().getTypeElement(view);
            if (element == null) return false;
            String pkg = processingEnv.getElementUtils().getPackageOf(element)
                    .getQualifiedName().toString();
            // Walk the enclosing type chain: private is never referenceable
            // from a sibling generated class; a non-public type is only
            // reachable when the generated class shares its package.
            for (Element current = element; current instanceof TypeElement type;
                    current = current.getEnclosingElement()) {
                if (type.getModifiers().contains(Modifier.PRIVATE)) return false;
                if (!type.getModifiers().contains(Modifier.PUBLIC)
                        && !pkg.equals(mappingPackage)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Read @JqView/@JsonView value() from mirrors without loading either class. */
    private static java.util.List<String> viewsFromMirrors(
            java.util.List<? extends javax.lang.model.element.AnnotationMirror> mirrors) {
        // Native annotations always win over bridge annotations, regardless
        // of declaration order (runtime ClassMapping precedence).
        java.util.List<String> nativeViews = viewsFromMirrorNamed(mirrors, JQ_VIEW_ANNOTATION);
        if (nativeViews != null) return nativeViews;
        return viewsFromMirrorNamed(mirrors, JSON_VIEW_ANNOTATION);
    }

    private static java.util.List<String> viewsFromMirrorNamed(
            java.util.List<? extends javax.lang.model.element.AnnotationMirror> mirrors,
            String annotationName) {
        for (var mirror : mirrors) {
            if (!mirror.getAnnotationType().toString().equals(annotationName)) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (!entry.getKey().getSimpleName().contentEquals("value")) continue;
                Object raw = entry.getValue().getValue();
                if (raw instanceof java.util.List<?> values) {
                    var names = new java.util.ArrayList<String>(values.size());
                    for (Object value : values) {
                        names.add(((TypeMirror) ((javax.lang.model.element.AnnotationValue) value)
                                .getValue()).toString());
                    }
                    return java.util.List.copyOf(names);
                }
                if (raw instanceof TypeMirror type) {
                    return java.util.List.of(type.toString());
                }
            }
            return java.util.List.of();
        }
        return null;
    }

    /**
     * Propagate field/component views to same-wired creator parameters
     * that do not declare their own (mirrors the runtime merge).
     */
    private static CreatorInfo mergeCreatorViews(CreatorInfo creator,
            java.util.Map<String, java.util.List<String>> viewsByJson) {
        if (creator == null || creator.delegating() || viewsByJson.isEmpty()) return creator;
        boolean changed = false;
        var params = new java.util.ArrayList<CreatorParamInfo>(creator.params().size());
        for (CreatorParamInfo param : creator.params()) {
            java.util.List<String> views = param.views();
            if (views == null) {
                views = viewsByJson.get(param.jsonName());
                if (views != null) changed = true;
            }
            params.add(views == param.views() ? param
                    : new CreatorParamInfo(param.name(), param.jsonName(), param.typeName(),
                            param.converterClass(), param.converterField(),
                            param.required(), views));
        }
        return changed ? new CreatorInfo(creator.delegating(), creator.label(),
                creator.constructPrefix(), java.util.List.copyOf(params)) : creator;
    }

    /**
     * Bridge rename for a record component. Jackson/JSON-B annotations land on
     * the field rather than the component, so fall back to the same-named
     * field's mirrors (same fallback as {@link #resolveJacksonAccess}).
     */
    private static String bridgeRenameForRecord(RecordComponentElement rc, TypeElement enclosing) {
        String name = bridgeRename(rc);
        if (name != null) return name;
        for (Element e : enclosing.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                name = bridgeRename(e);
                if (name != null) return name;
            }
        }
        return null;
    }

    /**
     * Read a string-valued {@code value} member from one annotation type's
     * mirrors (stringly-typed: no framework dependency). Empty values mean
     * "no rename" (Jackson's {@code USE_DEFAULT_NAME} is {@code ""}).
     */
    private static String renameFromMirrors(
            java.util.List<? extends javax.lang.model.element.AnnotationMirror> mirrors,
            String annotationName) {
        for (javax.lang.model.element.AnnotationMirror m : mirrors) {
            if (m.getAnnotationType().toString().equals(annotationName)) {
                for (var entry : m.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("value")) {
                        Object value = entry.getValue().getValue();
                        if (value instanceof String s && !s.isEmpty()) return s;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Bridge-required check for an element: Jackson {@code @JsonProperty}
     * with {@code required = true}, read off mirrors (stringly-typed).
     * Record components fall back to the same-named field, mirroring
     * {@link #bridgeRenameForRecord} (a null owner skips the fallback).
     */
    /**
     * Field-first-then-accessors merge (issue #286), mirroring the runtime
     * bridge's {@code selfThenAccessors} order: the field, then the
     * conventional getter, then the setter. The first non-null reader
     * verdict wins; a null-safe reader may return null to keep merging.
     */
    private static <R> R bridgeWithAccessors(Element field, Element getter, Element setter,
            java.util.function.Function<Element, R> reader) {
        R fromField = reader.apply(field);
        if (fromField != null) return fromField;
        if (getter != null) {
            R fromGetter = reader.apply(getter);
            if (fromGetter != null) return fromGetter;
        }
        if (setter != null) return reader.apply(setter);
        return null;
    }

    /** @JsonProperty(required=true) from mirrors (the accessor merge's required reader). */
    private static Boolean bridgeRequiredMirror(Element element) {
        return bridgeRequired(element, null) ? Boolean.TRUE : null;
    }

    /** The access value from a @JsonProperty mirror (the accessor merge's access reader). */
    private static String accessFromMirrors(Element element) {
        return jacksonAccessFromMirrors(element.getAnnotationMirrors());
    }

    /** @JsonAlias values found on a property's accessors (issue #286). */
    private static java.util.List<String> accessorAliases(Element getter, Element setter) {
        java.util.List<String> merged = new ArrayList<>();
        if (getter != null) merged.addAll(resolveElementAliases(getter));
        if (setter != null) merged.addAll(resolveElementAliases(setter));
        return merged;
    }

    private static boolean bridgeRequired(Element element, TypeElement enclosing) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonProperty")) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("required")
                        && Boolean.TRUE.equals(entry.getValue().getValue())) {
                    return true;
                }
            }
        }
        if (enclosing != null && element instanceof RecordComponentElement rc) {
            for (Element e : enclosing.getEnclosedElements()) {
                if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                    if (bridgeRequired(e, null)) return true;
                }
            }
        }
        return false;
    }

    /**
     * Aliases for a record component (issue #286): the component first,
     * then the backing field — {@code @JsonAlias} cannot target
     * RECORD_COMPONENT, so the annotation lands on the field, exactly the
     * {@link #bridgeRenameForRecord} fallback.
     */
    private static java.util.List<String> resolveRecordAliases(RecordComponentElement rc,
            TypeElement recordType) {
        java.util.List<String> aliases = resolveElementAliases(rc);
        for (Element e : recordType.getEnclosedElements()) {
            if (e.getKind() == ElementKind.FIELD && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                for (String alias : resolveElementAliases(e)) {
                    if (!aliases.contains(alias)) aliases.add(alias);
                }
            }
        }
        return aliases;
    }

    /**
     * Aliases for an element: native {@code @JqAlias} first, then the bridge
     * {@code @JsonAlias} mirror. Empty entries dropped. Never null.
     */
    private static java.util.List<String> resolveElementAliases(Element element) {
        var aliases = new ArrayList<String>();
        JqAlias nativeAnn = element.getAnnotation(JqAlias.class);
        if (nativeAnn != null) {
            for (String alias : nativeAnn.value()) {
                if (!alias.isEmpty() && !aliases.contains(alias)) aliases.add(alias);
            }
        }
        for (var mirror : element.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonAlias")) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (!entry.getKey().getSimpleName().contentEquals("value")) continue;
                Object value = entry.getValue().getValue();
                if (value instanceof java.util.List<?> items) {
                    for (Object item : items) {
                        Object itemValue = item instanceof javax.lang.model.element.AnnotationValue av
                                ? av.getValue() : item;
                        if (itemValue instanceof String s && !s.isEmpty() && !aliases.contains(s)) {
                            aliases.add(s);
                        }
                    }
                }
            }
        }
        return aliases;
    }

    /**
     * Resolve a custom string format for a date/time element: native
     * {@code @JqFormat} first, then the bridge {@code @JsonFormat} mirror
     * (element plus same-named-field fallback for record components,
     * mirroring {@link #bridgeRenameForRecord}). Null when default ISO
     * handling applies. Gaps report compile errors (the caller bails when a
     * marker is present but no spec comes back).
     */
    private JqFormat.Spec resolveFormatSpec(Element element, Element getter, Element setter,
                                            TypeElement declaringType, TypeElement recordEnclosing,
                                            String typeName, String fieldDesc) {
        // Native @JqFormat wins over every bridge annotation.
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.pattern().isEmpty()) {
            return validateFormatSpec(nativeAnn.pattern(), nativeAnn.timezone(),
                    nativeAnn.locale(), true, true, typeName, fieldDesc, element);
        }
        List<Element> sources = new ArrayList<>(4);
        sources.add(element);
        if (recordEnclosing != null && element instanceof RecordComponentElement rc) {
            Element backing = recordBackingField(recordEnclosing, rc);
            if (backing != null && backing != element) sources.add(backing);
        }
        if (getter != null && !sources.contains(getter)) sources.add(getter);
        if (setter != null && !sources.contains(setter)) sources.add(setter);

        // Bridge precedence matches runtime registration: all Jackson
        // @JsonFormat placements beat every JSON-B @JsonbDateFormat placement.
        String pattern = null;
        String timezone = "";
        String locale = "";
        for (Element source : sources) {
            String[] bridged = bridgeFormat(source);
            if (bridged != null && bridged[0] != null && !bridged[0].isEmpty()) {
                pattern = bridged[0];
                timezone = bridged[1];
                locale = bridged[2];
                break;
            }
        }
        boolean fromNative = false;
        if (pattern != null) {
            return validateFormatSpec(pattern, timezone, locale, fromNative, true,
                    typeName, fieldDesc, element);
        }

        // JSON-B @JsonbDateFormat on field/accessor (field first, then
        // accessors); an explicit "##default" stops wider-scope fallback.
        for (Element source : sources) {
            var mirror = mirrorOf(source, JSONB_DATE_FORMAT);
            if (mirror == null) continue;
            return jsonbDateFormatSpec(mirror, typeName, fieldDesc, element, false);
        }
        // Type- and package-level defaults apply to temporal properties only.
        if (!isTemporalDateName(typeName)) return null;
        TypeElement owner = declaringType;
        if (element.getKind() == ElementKind.FIELD
                && element.getEnclosingElement() instanceof TypeElement enclosingType) {
            owner = enclosingType;
        } else if (element instanceof RecordComponentElement && recordEnclosing != null) {
            owner = recordEnclosing;
        }
        if (owner == null) return null;
        for (TypeElement level = owner; level != null; level = superclassOf(level)) {
            var mirror = mirrorOf(level, JSONB_DATE_FORMAT);
            if (mirror != null) {
                return jsonbDateFormatSpec(mirror, typeName, fieldDesc, element, true);
            }
        }
        javax.lang.model.element.PackageElement pkg =
                processingEnv.getElementUtils().getPackageOf(owner);
        if (pkg != null) {
            var mirror = mirrorOf(pkg, JSONB_DATE_FORMAT);
            if (mirror != null) {
                return jsonbDateFormatSpec(mirror, typeName, fieldDesc, element, true);
            }
        }
        return null;
    }

    /** Resolve one JSON-B date-format mirror; time-in-millis fails the compile. */
    private JqFormat.Spec jsonbDateFormatSpec(
            javax.lang.model.element.AnnotationMirror mirror, String typeName,
            String fieldDesc, Element errorElement, boolean inheritedScope) {
        String pattern = mirrorString(mirror, "value", "##default");
        if (pattern == null || pattern.isEmpty() || pattern.equals("##default")) {
            return null; // explicit default ISO format
        }
        if (pattern.equals("##time-in-millis")) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JsonbDateFormat(\"##time-in-millis\") on '" + fieldDesc
                            + "' is not supported: JqFormat is string-pattern only",
                    errorElement);
            return null;
        }
        String locale = mirrorString(mirror, "locale", "##default");
        if (locale == null || locale.equals("##default")) locale = "";
        return validateFormatSpec(pattern, "", locale, false, false,
                typeName, fieldDesc, errorElement);
    }

    private JqFormat.Spec validateFormatSpec(String pattern, String timezone, String locale,
                                             boolean fromNative, boolean allowNumberMoot,
                                             String typeName, String fieldDesc,
                                             Element errorElement) {
        if (pattern == null || pattern.isEmpty()) return null;
        if (!isTemporalDateName(typeName)) {
            if (allowNumberMoot && !fromNative
                    && (isNumberTypeName(typeName) || isBooleanTypeName(typeName))) {
                // Moot: Jackson ignores DecimalFormat patterns on numbers
                // and booleans — drop the pattern, keep the shape (if any).
                return null;
            }
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc
                            + "': patterns need a date/time type (Instant, LocalDate/Time/DateTime,"
                            + " OffsetDateTime, ZonedDateTime)",
                    errorElement);
            return null;
        }
        try {
            io.hyperfoil.tools.jjq.mapper.TypeConverter.formatterFor(pattern, timezone, locale);
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': invalid pattern or zone (" + e.getMessage() + ")",
                    errorElement);
            return null;
        }
        return new JqFormat.Spec(pattern, timezone, locale);
    }

    /** True for the six date/time types supporting custom patterns. */
    private static boolean isTemporalDateName(String typeName) {
        return typeName.equals("java.time.Instant")
                || typeName.equals("java.time.LocalDate")
                || typeName.equals("java.time.LocalTime")
                || typeName.equals("java.time.LocalDateTime")
                || typeName.equals("java.time.OffsetDateTime")
                || typeName.equals("java.time.ZonedDateTime");
    }

    /** True for the numeric type names supporting string wire shapes. */
    private static boolean isNumberTypeName(String typeName) {
        return typeName.equals("byte") || typeName.equals("java.lang.Byte")
                || typeName.equals("short") || typeName.equals("java.lang.Short")
                || typeName.equals("int") || typeName.equals("java.lang.Integer")
                || typeName.equals("long") || typeName.equals("java.lang.Long")
                || typeName.equals("float") || typeName.equals("java.lang.Float")
                || typeName.equals("double") || typeName.equals("java.lang.Double")
                || typeName.equals("java.math.BigInteger")
                || typeName.equals("java.math.BigDecimal");
    }

    /** True for boolean type names (string wire shapes quote them). */
    private static boolean isBooleanTypeName(String typeName) {
        return typeName.equals("boolean") || typeName.equals("java.lang.Boolean");
    }

    /**
     * Bridge annotation sources for an element: the element itself plus the
     * same-named field for record components (Jackson/JSON-B annotations
     * target fields, not components).
     */
    private static Element[] formatSources(Element element, TypeElement enclosing) {
        Element fallback = element;
        if (enclosing != null && element instanceof RecordComponentElement rc) {
            fallback = null;
            for (Element e : enclosing.getEnclosedElements()) {
                if (e.getKind() == ElementKind.FIELD
                        && e.getSimpleName().contentEquals(rc.getSimpleName())) {
                    fallback = e;
                    break;
                }
            }
        }
        return fallback != null && fallback != element
                ? new Element[]{element, fallback} : new Element[]{element};
    }

    /**
     * String-shape flag for an element: native {@code @JqFormat(shape)}
     * first, then the bridged {@code @JsonFormat} shape. True only for
     * numbers and booleans with {@code STRING} (mirrors the runtime
     * {@code resolveShape} — codegen would otherwise misrender). Null when
     * an invalid combination reports a compile error (the caller bails).
     */
    private Boolean resolveShapeFlag(Element element, TypeElement enclosing, String typeName,
                                     javax.lang.model.type.TypeMirror type, String fieldDesc) {
        String shape = "ANY";
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.shape().name().equals("ANY")) {
            shape = nativeAnn.shape().name();
        } else {
            for (Element source : formatSources(element, enclosing)) {
                String[] bridged = bridgeFormat(source);
                if (bridged != null) {
                    shape = bridged[3];
                    break;
                }
            }
        }
        if (shape.equals("ANY")) return Boolean.FALSE;
        if (typeName.startsWith("java.util.Optional")) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': shape " + shape
                            + " is not supported on Optional (bind the inner type directly)",
                    element);
            return null;
        }
        if (shape.equals("STRING")) {
            return (isNumberTypeName(typeName) || isBooleanTypeName(typeName))
                    ? Boolean.TRUE : Boolean.FALSE;
        }
        // NUMBER is the default form: no-op on numbers, strings, and
        // characters; explicit failures mirror the runtime rule.
        if (isNumberTypeName(typeName) || typeName.equals("java.lang.String")
                || typeName.equals("char") || typeName.equals("java.lang.Character")) {
            return Boolean.FALSE;
        }
        if (isBooleanTypeName(typeName)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': shape NUMBER would render"
                            + " booleans as 0/1 — booleans stay booleans (jq wins on conflict)",
                    element);
            return null;
        }
        if (isTemporalDateName(typeName)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': shape NUMBER would render"
                            + " timestamps — string forms only (epoch output is out of scope)",
                    element);
            return null;
        }
        javax.lang.model.element.Element typeElement =
                processingEnv.getTypeUtils().asElement(type);
        if (typeElement != null && typeElement.getKind() == ElementKind.ENUM) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': shape NUMBER would render"
                            + " enum ordinals — enums serialize by name (ordinals are out of scope)",
                    element);
            return null;
        }
        return Boolean.FALSE;
    }

    /**
     * Bridge format reading: Jackson {@code @JsonFormat} mirror as
     * {@code [pattern, timezone, locale, shape]}, or null when absent.
     * Shapes never gate the spec (non-string shapes are no-ops on numbers
     * — verified on databind 2.18); shape handling lives in
     * {@link #resolveShapeFlag}.
     */
    private String[] bridgeFormat(Element element) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonFormat")) continue;
            String shape = "ANY";
            String pattern = null;
            String timezone = "";
            String locale = "";
            for (var entry : mirror.getElementValues().entrySet()) {
                String member = entry.getKey().getSimpleName().toString();
                Object value = entry.getValue().getValue();
                if (member.equals("shape") && value instanceof javax.lang.model.element.VariableElement ve) {
                    shape = ve.getSimpleName().toString();
                } else if (member.equals("pattern") && value instanceof String s) {
                    pattern = s;
                } else if (member.equals("timezone") && value instanceof String s) {
                    timezone = s.equals("##default") ? "" : s;
                } else if (member.equals("locale") && value instanceof String s) {
                    locale = s.equals("##default") ? "" : s;
                }
            }
            if (pattern == null || pattern.isEmpty()) return new String[]{null, "", "", shape};
            return new String[]{pattern, timezone, locale, shape};
        }
        return null;
    }

    /**
     * True when the element carries any format marker — native
     * {@code @JqFormat} or a bridged {@code @JsonFormat} — regardless of
     * members (issue #286). The accessor shape merge stops at the first
     * marker, mirroring the runtime {@code resolveShape} first-match.
     */
    private static boolean hasFormatMarker(Element element) {
        if (element.getAnnotation(JqFormat.class) != null) return true;
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonFormat")) {
                return true;
            }
        }
        return false;
    }

    /** Package-qualified name of the package declaring {@code type}. */
    private static String enclosingPackageName(TypeElement type) {
        Element current = type.getEnclosingElement();
        while (current != null && current.getKind() != ElementKind.PACKAGE) {
            current = current.getEnclosingElement();
        }
        return current instanceof javax.lang.model.element.PackageElement pkg
                ? pkg.getQualifiedName().toString() : "";
    }

    /**
     * True when the element carries a pattern-bearing format marker (bail
     * check): a native pattern, or a bridged pattern member. Shape-only and
     * bare markers never bail — they generate normally (with a string-shape
     * flag when applicable).
     */
    private static boolean hasPatternMarker(Element element) {
        if (element == null) return false;
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.pattern().isEmpty()) return true;
        for (var mirror : element.getAnnotationMirrors()) {
            String annotation = mirror.getAnnotationType().toString();
            if (annotation.equals("com.fasterxml.jackson.annotation.JsonFormat")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().toString().equals("pattern")
                            && entry.getValue().getValue() instanceof String s
                            && !s.isEmpty()) {
                        return true;
                    }
                }
            } else if (annotation.equals(JSONB_DATE_FORMAT)
                    && hasJsonbDateFormatPatternMarker(mirror)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasJsonbDateFormatPatternMarker(Element element) {
        if (element == null) return false;
        return hasJsonbDateFormatPatternMarker(mirrorOf(element, JSONB_DATE_FORMAT));
    }

    private static boolean hasJsonbDateFormatPatternMarker(
            javax.lang.model.element.AnnotationMirror mirror) {
        if (mirror == null) return false;
        var value = mirrorMember(mirror, "value");
        if (value == null || !(value.getValue() instanceof String s)) return false;
        return !s.isEmpty() && !s.equals("##default");
    }

    /**
     * Extraction program for a JSON field name: {@code .name} for plain ASCII
     * identifiers, {@code ."..."} (escaped) otherwise — {@code .host-paths}
     * would parse as a subtraction (issue #103). Both forms compile to
     * {@code DOT_FIELD}, so the {@code FIELD_ACCESS} fast path is preserved.
     */
    static String fieldProgram(String jsonName) {
        if (isPlainIdentifier(jsonName)) return "." + jsonName;
        return ".\"" + jsonName.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** ASCII identifier check; anything else (dashes, spaces, non-ASCII) needs quoting. */
    private static boolean isPlainIdentifier(String s) {
        if (s.isEmpty()) return false;
        char c0 = s.charAt(0);
        if (c0 != '_' && (c0 < 'a' || c0 > 'z') && (c0 < 'A' || c0 > 'Z')) return false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '_' && (c < 'a' || c > 'z') && (c < 'A' || c > 'Z') && (c < '0' || c > '9')) {
                return false;
            }
        }
        return true;
    }

    /** Resolve class-level @JqNaming, defaulting to IDENTITY. */
    private JqNaming.Strategy resolveNamingStrategy(TypeElement type) {
        JqNaming naming = type.getAnnotation(JqNaming.class);
        if (naming != null) return naming.value();
        // Jackson's @JsonNaming by simple name (issue #286), mirroring the
        // runtime bridge: databind strategy classes matched by simple name,
        // well-known families mapped, customs stay identity.
        for (var mirror : type.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString().endsWith(".JsonNaming")) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (!entry.getKey().getSimpleName().contentEquals("value")) continue;
                Object value = entry.getValue().getValue();
                String simple = value instanceof javax.lang.model.type.TypeMirror tm
                        ? simpleNameOf(tm) : String.valueOf(value);
                int lastDot = simple.lastIndexOf('.');
                if (lastDot >= 0) simple = simple.substring(lastDot + 1);
                return switch (simple) {
                    case "SnakeCaseStrategy" -> JqNaming.Strategy.SNAKE_CASE;
                    case "UpperSnakeCaseStrategy" -> JqNaming.Strategy.UPPER_SNAKE_CASE;
                    case "LowerCamelCaseStrategy" -> JqNaming.Strategy.LOWER_CAMEL_CASE;
                    case "UpperCamelCaseStrategy" -> JqNaming.Strategy.UPPER_CAMEL_CASE;
                    case "LowerCaseStrategy" -> JqNaming.Strategy.LOWER_CASE;
                    case "KebabCaseStrategy" -> JqNaming.Strategy.KEBAB_CASE;
                    case "LowerDotCaseStrategy" -> JqNaming.Strategy.LOWER_DOT_CASE;
                    default -> JqNaming.Strategy.IDENTITY;
                };
            }
        }
        return JqNaming.Strategy.IDENTITY;
    }

    /** Final segment of a type name ({@code a.b.C} or {@code a.b$C}). */
    private static String simpleNameOf(javax.lang.model.type.TypeMirror tm) {
        String name = tm.toString();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) name = name.substring(dot + 1);
        int dollar = name.lastIndexOf('$');
        return dollar >= 0 ? name.substring(dollar + 1) : name;
    }

    /** Metadata for one creator parameter. */
    record CreatorParamInfo(String name, String jsonName, String typeName,
                            String converterClass, String converterField, boolean required,
                            java.util.List<String> views) {}

    /**
     * Metadata for a {@code @JqCreator}/{@code @JsonCreator} deserialization
     * creator. Delegating creators (single unnamed parameter) bind scalar
     * documents; property creators bind object documents by parameter name.
     */
    record CreatorInfo(boolean delegating, String label, String constructPrefix,
                       List<CreatorParamInfo> params) {}

    /**
     * Resolve a {@code @JqCreator}/{@code @JsonCreator} deserialization
     * creator on the mapped type (null when absent). Native wins; an invalid
     * native creator reports a compile error (the caller bails when a marker
     * is present but no info comes back). Mirrors the runtime
     * {@code CreatorSpec} rules: single unnamed parameter delegates scalars,
     * anything else binds properties by name.
     */
    private CreatorInfo resolveCreatorInfo(TypeElement type, String sourceSimpleName,
            String mappingPackage,
            java.util.Map<String, String> convFields, java.util.Set<String> usedConvNames) {
        var nativeCandidates = new ArrayList<javax.lang.model.element.ExecutableElement>();
        var bridgeCandidates = new ArrayList<javax.lang.model.element.ExecutableElement>();
        for (Element enclosed : type.getEnclosedElements()) {
            if (!(enclosed instanceof javax.lang.model.element.ExecutableElement executable)) continue;
            var kind = executable.getKind();
            if (kind != ElementKind.METHOD && kind != ElementKind.CONSTRUCTOR) continue;
            if (executable.getAnnotation(JqCreator.class) != null) {
                nativeCandidates.add(executable);
            } else {
                String mode = jsonCreatorMode(executable);
                if (mode == null) continue;
                int params = executable.getParameters().size();
                if (mode.equals("PROPERTIES") && params >= 1) bridgeCandidates.add(executable);
                else if (mode.equals("DELEGATING") && params == 1) bridgeCandidates.add(executable);
                else if (mode.equals("DEFAULT") && params >= 1) bridgeCandidates.add(executable);
            }
        }
        javax.lang.model.element.ExecutableElement executable;
        boolean nativeAnn;
        if (!nativeCandidates.isEmpty()) {
            if (nativeCandidates.size() > 1) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqCreator on " + type.getQualifiedName()
                                + ": at most one creator per type",
                        type);
                return null;
            }
            executable = nativeCandidates.get(0);
            nativeAnn = true;
        } else if (!bridgeCandidates.isEmpty()) {
            if (bridgeCandidates.size() > 1) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JsonCreator on " + type.getQualifiedName()
                                + ": at most one creator per type",
                        type);
                return null;
            }
            executable = bridgeCandidates.get(0);
            nativeAnn = false;
        } else {
            return null;
        }
        String label = nativeAnn ? "@JqCreator" : "@JsonCreator";
        boolean isMethod = executable.getKind() == ElementKind.METHOD;
        if (isMethod && !executable.getModifiers().contains(Modifier.PUBLIC)
                && executable.getModifiers().contains(Modifier.PRIVATE)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    label + " on " + type.getQualifiedName()
                            + ": the creator must be public (or non-private in this package)"
                            + " — generated code shares the package, not the class",
                    executable);
            return null;
        }
        if (executable.getParameters().isEmpty()) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    label + " on " + type.getQualifiedName()
                            + ": creators need at least one parameter",
                    executable);
            return null;
        }
        if (isMethod && !processingEnv.getTypeUtils()
                .isAssignable(executable.getReturnType(), type.asType())) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    label + " on " + type.getQualifiedName()
                            + ": the factory must return " + type.getSimpleName(),
                    executable);
            return null;
        }
        var params = new ArrayList<CreatorParamInfo>();
        boolean anyExplicitName = false;
        for (var param : executable.getParameters()) {
            if (param.getAnnotation(JqField.class) != null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        label + " on " + type.getQualifiedName()
                                + ": @JqField programs are not supported on creator parameters"
                                + " (rename with @JqName instead)",
                        param);
                return null;
            }
            if (param.getAnnotation(JqAdapter.class) != null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        label + " on " + type.getQualifiedName()
                                + ": @JqAdapter is not supported on creator parameters"
                                + " (use @JqConverter instead)",
                        param);
                return null;
            }
            JqName jqNameAnn = param.getAnnotation(JqName.class);
            String jqName = jqNameAnn != null && !jqNameAnn.value().isEmpty()
                    ? jqNameAnn.value() : null;
            String wire = jqName != null ? jqName : bridgeRename(param);
            String paramName = param.getSimpleName().toString();
            String jsonName = wire != null ? wire : paramName;
            if (wire != null) anyExplicitName = true;
            String paramType = unannotatedTypeName(param.asType());
            String converterClass = resolveConverterClass(param);
            if (converterClass != null && !validateConverter(param, mappingPackage)) return null;
            if (converterClass == null) {
                String bridged = resolveBridgeConverterClass(type, new Element[]{param}, param,
                        type, param.asType(), mappingPackage,
                        label + " parameter " + paramName);
                if ("".equals(bridged)) return null;
                converterClass = bridged;
            }
            String converterField = converterClass != null
                    ? converterFieldFor(convFields, usedConvNames, converterClass) : null;
            boolean paramRequired = param.getAnnotation(JqRequired.class) != null
                    || bridgeRequired(param, null);
            java.util.List<String> paramViews = resolveViews(param);
            if (!viewsAccessible(paramViews, mappingPackage)) return null;
            params.add(new CreatorParamInfo(paramName, jsonName, paramType, converterClass, converterField,
                    paramRequired, paramViews));
        }
        boolean delegating = params.size() == 1 && !anyExplicitName;
        String methodName = executable.getSimpleName().toString();
        String constructPrefix = isMethod
                ? sourceSimpleName + "." + methodName + "("
                : "new " + sourceSimpleName + "(";
        return new CreatorInfo(delegating, label, constructPrefix, List.copyOf(params));
    }

    /** True when the type carries any creator marker (bail check for failed resolution). */
    private static boolean hasCreatorMarker(TypeElement type) {
        for (Element enclosed : type.getEnclosedElements()) {
            if (!(enclosed instanceof javax.lang.model.element.ExecutableElement executable)) continue;
            var kind = executable.getKind();
            if (kind != ElementKind.METHOD && kind != ElementKind.CONSTRUCTOR) continue;
            if (executable.getAnnotation(JqCreator.class) != null) return true;
            if (jsonCreatorMode(executable) != null) return true;
        }
        return false;
    }

    /** True when the type carries any builder marker (native or bridge). */
    private static boolean hasBuilderMarker(TypeElement type) {
        if (type.getAnnotation(JqBuilder.class) != null) return true;
        for (var mirror : type.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString().endsWith(".JsonDeserialize")) continue;
            // Only a declared builder counts (issue #286): @JsonDeserialize
            // without one is not a builder marker — the runtime BuilderSpec
            // resolves builders from the builder attribute alone, so a bare
            // annotation must codegen normally instead of erroring/aborting.
            for (var entry : mirror.getElementValues().entrySet()) {
                if (!entry.getKey().getSimpleName().contentEquals("builder")) continue;
                Object value = entry.getValue().getValue();
                if (value instanceof javax.lang.model.type.TypeMirror tm) {
                    if (tm.toString().equals("java.lang.Void")) return false;
                    return true;
                }
                return String.valueOf(value) != null
                        && !String.valueOf(value).equals("java.lang.Void");
            }
        }
        return false;
    }

    /**
     * Resolve builder binding for a POJO (null when unconfigured). Native
     * {@code @JqBuilder} wins over the Jackson pair; gaps report compile
     * errors (the caller bails when a marker is present but no info comes
     * back). Mirrors the runtime {@code BuilderSpec} rules: one binder per
     * deserializable field, terminal build method, factory or no-arg
     * construction.
     */
    private BuilderInfo resolveBuilderInfo(TypeElement type, String classSourceName,
            List<PropertyInfo> properties) {
        JqBuilder nativeAnn = type.getAnnotation(JqBuilder.class);
        String builderName = null;
        String factory = "";
        String prefix = "with";
        String build = "build";
        boolean nativeDecl = nativeAnn != null;
        if (nativeDecl) {
            // Class-valued members read via mirrors (direct access throws
            // MirroredTypeException for same-round classes).
            for (var mirror : type.getAnnotationMirrors()) {
                if (!mirror.getAnnotationType().toString()
                        .equals("io.hyperfoil.tools.jjq.mapper.JqBuilder")) continue;
                for (var entry : mirror.getElementValues().entrySet()) {
                    String member = entry.getKey().getSimpleName().toString();
                    Object value = entry.getValue().getValue();
                    if (member.equals("value") && value instanceof javax.lang.model.type.TypeMirror tm) {
                        builderName = tm.toString();
                    } else if (value instanceof String s) {
                        if (member.equals("factory")) factory = s;
                        else if (member.equals("prefix")) prefix = s;
                        else if (member.equals("build")) build = s;
                    }
                }
            }
            if (builderName == null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqBuilder on " + type.getQualifiedName() + " needs a builder class",
                        type);
                return null;
            }
        } else {
            for (var mirror : type.getAnnotationMirrors()) {
                if (!mirror.getAnnotationType().toString().endsWith(".JsonDeserialize")) continue;
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("builder")) {
                        Object value = entry.getValue().getValue();
                        if (value instanceof javax.lang.model.type.DeclaredType dt
                                && dt.asElement() instanceof TypeElement builderType) {
                            String candidate = builderType.getQualifiedName().toString();
                            // Explicit builder=Void is the none-sentinel, not
                            // a builder class (issue #286 review): resolve as
                            // unconfigured so codegen proceeds normally
                            // instead of erroring on "Builder java.lang.Void
                            // needs a no-arg constructor", matching the
                            // runtime bridge's Void check.
                            if (!candidate.equals("java.lang.Void")) {
                                builderName = candidate;
                            }
                        }
                    }
                }
            }
            if (builderName == null) return null;
            TypeElement builderType =
                    processingEnv.getElementUtils().getTypeElement(builderName);
            if (builderType != null) {
                for (var mirror : builderType.getAnnotationMirrors()) {
                    if (!mirror.getAnnotationType().toString().endsWith(".JsonPOJOBuilder")) continue;
                    for (var entry : mirror.getElementValues().entrySet()) {
                        String member = entry.getKey().getSimpleName().toString();
                        Object value = entry.getValue().getValue();
                        if (!(value instanceof String s) || s.equals("<none>")) continue;
                        // An empty withPrefix is meaningful (issue #285):
                        // Lombok @Builder/@Jacksonized fluent setters are
                        // name(v), not withName(v); only an empty
                        // buildMethodName keeps its default.
                        if (member.equals("buildMethodName")) {
                            if (!s.isEmpty()) build = s;
                        } else if (member.equals("withPrefix")) {
                            prefix = s;
                        }
                    }
                }
            }
        }
        TypeElement builderType = processingEnv.getElementUtils().getTypeElement(builderName);
        if (builderType == null) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Cannot resolve builder class " + builderName + " for " + type.getQualifiedName(),
                    type);
            return null;
        }
        String builderSourceName = sourceNameOf(builderType, type);
        // Factory on the value type, else the builder no-arg constructor.
        boolean hasFactory = false;
        if (!factory.isEmpty()) {
            boolean found = false;
            for (Element enclosed : type.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.METHOD
                        && enclosed.getSimpleName().contentEquals(factory)
                        && enclosed instanceof javax.lang.model.element.ExecutableElement method
                        && method.getParameters().isEmpty()
                        && method.getModifiers().contains(Modifier.STATIC)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "Builder factory '" + factory + "' must be a static no-arg method on "
                                + type.getQualifiedName(),
                        type);
                return null;
            }
            hasFactory = true;
        } else {
            boolean hasCtor = false;
            for (Element enclosed : builderType.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.CONSTRUCTOR
                        && enclosed instanceof javax.lang.model.element.ExecutableElement ctor
                        && ctor.getParameters().isEmpty()) {
                    hasCtor = true;
                    break;
                }
            }
            if (!hasCtor) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "Builder " + builderName + " needs a no-arg constructor (or name a factory)",
                        type);
                return null;
            }
        }
        // Terminal build method returning the value type.
        boolean hasBuild = false;
        for (Element enclosed : builderType.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.METHOD
                    && enclosed.getSimpleName().contentEquals(build)
                    && enclosed instanceof javax.lang.model.element.ExecutableElement method
                    && method.getParameters().isEmpty()
                    && !method.getModifiers().contains(Modifier.STATIC)
                    && processingEnv.getTypeUtils().isAssignable(method.getReturnType(), type.asType())) {
                hasBuild = true;
                break;
            }
        }
        if (!hasBuild) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Builder " + builderName + " has no terminal method '" + build + "()' returning "
                            + type.getSimpleName(),
                    type);
            return null;
        }
        // One binder per deserializable field.
        var bound = new ArrayList<BuilderFieldInfo>();
        for (PropertyInfo prop : properties) {
            if (prop.ignored() || prop.skipDeserialize()) continue;
            String candidate = prefix.isEmpty() ? prop.name()
                    : prefix + Character.toUpperCase(prop.name().charAt(0)) + prop.name().substring(1);
            boolean found = false;
            boolean isVoid = false;
            for (Element enclosed : builderType.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD
                        || !enclosed.getSimpleName().contentEquals(candidate)) continue;
                if (!(enclosed instanceof javax.lang.model.element.ExecutableElement method)
                        || method.getParameters().size() != 1
                        || method.getModifiers().contains(Modifier.STATIC)) continue;
                String paramType = unannotatedTypeName(method.getParameters().get(0).asType());
                if (!paramType.equals(prop.typeName()) && !boxedEquals(paramType, prop.typeName())) continue;
                found = true;
                isVoid = method.getReturnType().getKind() == javax.lang.model.type.TypeKind.VOID;
                break;
            }
            if (!found) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "No builder method '" + candidate + "(" + prop.typeName() + ")' on "
                                + builderName + " for field '" + prop.name() + "'",
                        type);
                return null;
            }
            bound.add(new BuilderFieldInfo(prop.jsonName(), candidate, isVoid));
        }
        String factoryPrefix = hasFactory
                ? classSourceName + "." + factory + "()"
                : "new " + builderSourceName + "()";
        String infoLabel = nativeDecl ? "@JqBuilder" : "@JsonDeserialize";
        return new BuilderInfo(builderSourceName, factoryPrefix, build, infoLabel, List.copyOf(bound));
    }

    /** Source-level name of a (possibly nested) type, for generated code. */
    private static String sourceNameOf(TypeElement builderType, TypeElement context) {
        String qualified = builderType.getQualifiedName().toString();
        String pkg = processingPackageOf(context);
        if (!pkg.isEmpty() && qualified.startsWith(pkg + ".")) {
            return qualified.substring(pkg.length() + 1);
        }
        return qualified;
    }

    /** Boxed equivalence for binder parameter matching (int ↔ Integer, ...). */
    private static boolean boxedEquals(String a, String b) {
        return boxedName(a).equals(boxedName(b));
    }

    /** Package of a type element (empty for the default package). */
    private static String processingPackageOf(TypeElement type) {
        String qualified = type.getQualifiedName().toString();
        int dot = qualified.lastIndexOf('.');
        String simple = type.getSimpleName().toString();
        if (dot < 0) return "";
        String pkg = qualified.substring(0, dot);
        // Strip nesting (Outer.Inner -> package of Outer).
        Element enclosing = type.getEnclosingElement();
        while (enclosing != null
                && (enclosing.getKind() == ElementKind.CLASS
                    || enclosing.getKind() == ElementKind.RECORD
                    || enclosing.getKind() == ElementKind.INTERFACE
                    || enclosing.getKind() == ElementKind.ENUM)) {
            int cut = pkg.lastIndexOf('.');
            pkg = cut < 0 ? "" : pkg.substring(0, cut);
            enclosing = enclosing.getEnclosingElement();
        }
        return pkg;
    }

    /** The {@code @JsonCreator} mode name (stringly-typed: no framework dependency). */
    private static String jsonCreatorMode(javax.lang.model.element.ExecutableElement executable) {
        for (var mirror : executable.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonCreator")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("mode")) {
                        return entry.getValue().getValue().toString();
                    }
                }
                return "DEFAULT";
            }
        }
        return null;
    }

    /** Metadata for one builder-bound field. */
    record BuilderFieldInfo(String jsonName, String binderName, boolean isVoid) {}

    /**
     * Metadata for a {@code @JqBuilder}/{@code @JsonDeserialize} builder
     * binding on a POJO. Construction is a builder instance plus one call
     * per bound field plus the terminal build call.
     */
    record BuilderInfo(String builderSourceName, String factory, String build, String label,
                       List<BuilderFieldInfo> bound) {}

    /**
     * Select the enforced required wires, mirroring the runtime rules:
     * property creators bind by parameter name (component markers apply
     * only where the creator binds that wire, anything else fails fast);
     * delegating creators bind whole scalars (any component marker fails
     * fast); canonical binding enforces component markers, and programs
     * cannot prove presence (fail fast). Returns null on error (reported).
     */
    private List<String> resolveRequiredWires(TypeElement type, List<ComponentInfo> components,
            List<String> componentRequired, CreatorInfo creator) {
        if (creator != null && !creator.delegating()) {
            var paramWires = new java.util.HashSet<String>();
            for (var p : creator.params()) paramWires.add(p.jsonName());
            for (String wire : componentRequired) {
                if (!paramWires.contains(wire)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "@JqRequired on '" + wire + "' of " + type.getQualifiedName()
                                    + " is never bound: the creator binds other wires"
                                    + " (mark the creator parameter instead)",
                            type);
                    return null;
                }
            }
            var required = new ArrayList<String>();
            for (var p : creator.params()) {
                if (p.required()) required.add(p.jsonName());
            }
            return required;
        }
        if (creator != null) {
            if (!componentRequired.isEmpty()) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqRequired on '" + componentRequired.get(0) + "' of "
                                + type.getQualifiedName() + " is never bound: the creator"
                                + " binds whole scalars (mark nothing — scalars are always present)",
                        type);
                return null;
            }
            return List.of();
        }
        for (var comp : components) {
            if (!comp.ignored() && comp.hasJqField() && componentRequired.contains(comp.jsonName())) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqRequired on '" + comp.name() + "' of " + type.getQualifiedName()
                                + ": required needs a direct lookup (@JqField programs cannot prove presence)",
                        type);
                return null;
            }
        }
        return componentRequired;
    }

    /**
     * POJO twin of the record selection above (mirrors the runtime rules
     * for properties instead of components).
     */
    private List<String> resolvePojoRequiredWires(TypeElement type, List<PropertyInfo> properties,
            List<String> propertyRequired, CreatorInfo creator) {
        if (creator != null && !creator.delegating()) {
            var paramWires = new java.util.HashSet<String>();
            for (var p : creator.params()) paramWires.add(p.jsonName());
            for (String wire : propertyRequired) {
                if (!paramWires.contains(wire)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "@JqRequired on '" + wire + "' of " + type.getQualifiedName()
                                    + " is never bound: the creator binds other wires"
                                    + " (mark the creator parameter instead)",
                            type);
                    return null;
                }
            }
            var required = new ArrayList<String>();
            for (var p : creator.params()) {
                if (p.required()) required.add(p.jsonName());
            }
            return required;
        }
        if (creator != null) {
            if (!propertyRequired.isEmpty()) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqRequired on '" + propertyRequired.get(0) + "' of "
                                + type.getQualifiedName() + " is never bound: the creator"
                                + " binds whole scalars (mark nothing — scalars are always present)",
                        type);
                return null;
            }
            return List.of();
        }
        for (var prop : properties) {
            if (!prop.ignored() && prop.hasJqField() && propertyRequired.contains(prop.jsonName())) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqRequired on '" + prop.name() + "' of " + type.getQualifiedName()
                                + ": required needs a direct lookup (@JqField programs cannot prove presence)",
                        type);
                return null;
            }
        }
        return propertyRequired;
    }

    /**
     * Serialization order for a type: native {@code @JqOrder} first, then
     * Jackson {@code @JsonPropertyOrder}, then JSON-B
     * {@code @JsonbPropertyOrder} (inherited from superclasses; its names
     * are original Java property names and are translated to wire names via
     * the already-resolved items). Null when unconfigured.
     */
    private <T> JqOrder.Spec orderSpecFor(TypeElement type, List<T> items,
                                          java.util.function.Function<T, String> javaName,
                                          java.util.function.Function<T, String> jsonName) {
        JqOrder nativeAnn = type.getAnnotation(JqOrder.class);
        if (nativeAnn != null) {
            return new JqOrder.Spec(java.util.List.of(nativeAnn.value()), nativeAnn.alphabetic());
        }
        for (var mirror : type.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString().endsWith(".JsonPropertyOrder")) continue;
            var explicit = new ArrayList<String>();
            boolean alphabetic = false;
            for (var entry : mirror.getElementValues().entrySet()) {
                String member = entry.getKey().getSimpleName().toString();
                Object value = entry.getValue().getValue();
                if (member.equals("value") && value instanceof java.util.List<?> values) {
                    for (Object item : values) {
                        Object itemValue =
                                item instanceof javax.lang.model.element.AnnotationValue av
                                        ? av.getValue() : item;
                        if (itemValue instanceof String s) explicit.add(s);
                    }
                } else if (member.equals("alphabetic") && Boolean.TRUE.equals(value)) {
                    alphabetic = true;
                }
            }
            return new JqOrder.Spec(explicit, alphabetic);
        }
        for (TypeElement level = type; level != null; level = superclassOf(level)) {
            var mirror = mirrorOf(level, JSONB_PROPERTY_ORDER);
            if (mirror == null) continue;
            var wireByJava = new java.util.HashMap<String, String>();
            for (T item : items) {
                String java = javaName.apply(item);
                if (java != null) wireByJava.putIfAbsent(java, jsonName.apply(item));
            }
            var explicit = new ArrayList<String>();
            for (String java : mirrorStringList(mirror, "value")) {
                if (java == null || java.isEmpty()) continue;
                explicit.add(wireByJava.getOrDefault(java, java));
            }
            return new JqOrder.Spec(explicit, false);
        }
        return null;
    }

    /**
     * Validate an order spec against bound wires (unknown names fail fast).
     * Sorting itself happens at emission from the validated spec; binding
     * lists stay declaration-ordered (constructor alignment depends on it).
     */
    private <T> boolean validateOrderSpec(TypeElement type, List<T> items,
                                          java.util.function.Function<T, String> jsonName,
                                          JqOrder.Spec spec) {
        if (spec == null) return true;
        var known = new java.util.HashSet<String>();
        for (T item : items) known.add(jsonName.apply(item));
        for (String name : spec.explicit()) {
            if (!known.contains(name)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@JqOrder on " + type.getQualifiedName()
                                + ": unknown wire name '" + name + "'",
                        type);
                return false;
            }
        }
        return true;
    }

    record ComponentInfo(String name, String jsonName, String typeName, String jqExpr, boolean ignored, boolean hasJqField,
                         String inclusion, String converterClass, boolean nestedRecord, boolean nestedMapped,
                         boolean skipSerialize, boolean skipDeserialize, AdapterInfo adapter,
                         String converterField, java.util.List<String> aliases,
                         io.hyperfoil.tools.jjq.mapper.JqFormat.Spec format, boolean stringShape,
                         java.util.List<String> views, java.util.List<String> secureRoles) {}

    /**
     * Metadata for a single POJO field. {@code privateField} means "binds
     * through a cached reflection handle": private fields, and non-public
     * fields declared outside the mapped class's package (issue #286
     * review) — the same F_ handle machinery as runtime reflection.
     * {@code inheritedField} marks superclass-declared fields, whose F_
     * lookup must walk the chain (plain getDeclaredField misses them).
     */
    record PropertyInfo(String name, String jsonName, String typeName, String jqExpr, boolean ignored, boolean hasJqField,
                        String getterName, String setterName, boolean isPublicField, String inclusion,
                        String converterClass, boolean nestedRecord, boolean nestedMapped,
                        boolean skipSerialize, boolean skipDeserialize,
                        boolean privateField, boolean finalField, AdapterInfo adapter,
                        String converterField, java.util.List<String> aliases,
                        io.hyperfoil.tools.jjq.mapper.JqFormat.Spec format, boolean stringShape,
                        boolean inheritedField, java.util.List<String> views,
                        java.util.List<String> secureRoles) {}

    /**
     * Shared {@code CONV_} field name per converter class, first-seen order
     * (issue #116): fields sharing a class share one static instance.
     * Colliding simple names disambiguate with a counter suffix.
     *
     * @return the full field name (including the {@code CONV_} prefix)
     */
    private static String converterFieldFor(java.util.Map<String, String> assigned,
            java.util.Set<String> used, String converterClass) {
        return assigned.computeIfAbsent(converterClass, cls -> {
            String base = "CONV_" + cls.substring(cls.lastIndexOf('.') + 1)
                    .toUpperCase(java.util.Locale.ROOT);
            String name = base;
            for (int i = 2; used.contains(name); i++) name = base + "_" + i;
            used.add(name);
            return name;
        });
    }

    /**
     * Compile-time adapter descriptor: resolved method names plus call shapes
     * for direct static emission (issue #120). The owner is always the
     * field's declared type, so it is not stored.
     */
    record AdapterInfo(String fromName, boolean fromString, String toName, boolean toStatic,
                       boolean toStringForm) {}

    /**
     * Any-setter/any-getter methods discovered on a mapped type (issues #87, #266).
     * Null names mean absent. {@code setterValueType} holds the second parameter's
     * unannotated Java type name ({@code JqValue}, {@code Object}, or any typed value).
     */
    record AnyInfo(String setterName, String setterValueType, String getterName) {
        static final AnyInfo NONE = new AnyInfo(null, null, null);

        boolean hasSetter() { return setterName != null; }
        boolean hasGetter() { return getterName != null; }
        boolean setterTakesJqValue() { return "io.hyperfoil.tools.jjq.value.JqValue".equals(setterValueType); }
        boolean setterTakesObject() { return "java.lang.Object".equals(setterValueType); }
    }

    /**
     * Implied property name of an any-getter method: strip get/is prefix, decapitalize.
     * Null when the name carries no prefix (caller falls back to exact-name match).
     */
    static String anyGetterPropertyName(String methodName) {
        String stripped = null;
        if (methodName.startsWith("get") && methodName.length() > 3) {
            stripped = methodName.substring(3);
        } else if (methodName.startsWith("is") && methodName.length() > 2) {
            stripped = methodName.substring(2);
        }
        if (stripped == null || stripped.isEmpty()) return null;
        return Character.toLowerCase(stripped.charAt(0)) + stripped.substring(1);
    }

    /**
     * Discover {@code @JqAnySetter}/{@code @JqAnyGetter} methods on a mapped type.
     * Bridge method-form marks (Jackson {@code @JsonAnySetter}/{@code @JsonAnyGetter})
     * count the same as native ones, mirroring the runtime bridges (issue #105):
     * without this the any-getter is hijacked as a bean getter (double emission)
     * while the write fallback references an undeclared field constant (fatal).
     * Reports compile errors for malformed signatures (mirrors the runtime validation).
     *
     * @return the discovered methods, or {@link AnyInfo#NONE} when neither is present
     */
    private AnyInfo resolveAnyInfo(TypeElement type) {
        var acc = new AnyAcc();
        // Superclass chain first (most specific wins), then implemented
        // interfaces breadth-first: the runtime discovers any-methods via
        // getMethods(), which sees inherited and interface-default methods
        // alike (issues #107.1, 0.2 scope item 3). First mark per role wins.
        var seen = new java.util.HashSet<String>();
        var queue = new java.util.ArrayDeque<TypeElement>();
        for (TypeElement t = type; t != null; t = superclassOf(t)) {
            queue.addLast(t);
        }
        while (!queue.isEmpty()) {
            TypeElement t = queue.removeFirst();
            if (!seen.add(t.getQualifiedName().toString())) continue;
            if (!scanAnyMethods(type, t, acc)) return AnyInfo.NONE;
            if (acc.setterName != null && acc.getterName != null) break;
            for (javax.lang.model.type.TypeMirror iface : t.getInterfaces()) {
                if (iface.getKind() != javax.lang.model.type.TypeKind.DECLARED) continue;
                Element element = ((javax.lang.model.type.DeclaredType) iface).asElement();
                if (element instanceof TypeElement ite) queue.addLast(ite);
            }
        }
        if (acc.setterName == null && acc.getterName == null) return AnyInfo.NONE;
        return new AnyInfo(acc.setterName, acc.setterValueType, acc.getterName);
    }

    /** Mutable accumulator for any-method discovery across the hierarchy walk. */
    private static final class AnyAcc {
        String setterName;
        String setterValueType;
        String getterName;
        final java.util.List<javax.lang.model.element.ExecutableElement> disabledSetters =
                new java.util.ArrayList<>();
        final java.util.List<javax.lang.model.element.ExecutableElement> disabledGetters =
                new java.util.ArrayList<>();
    }

    /**
     * Scan one type's declared methods for any-setter/any-getter marks.
     *
     * @return false when a marked method is malformed (error already reported)
     */
    private boolean scanAnyMethods(TypeElement rootType, TypeElement t, AnyAcc acc) {
        for (Element enclosed : t.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) continue;
            var method = (javax.lang.model.element.ExecutableElement) enclosed;
            if (acc.setterName == null) {
                boolean nativeSetter = enclosed.getAnnotation(JqAnySetter.class) != null;
                Boolean jacksonSetter = nativeSetter ? null
                        : mirrorEnabledFlag(enclosed, "com.fasterxml.jackson.annotation.JsonAnySetter");
                if (Boolean.FALSE.equals(jacksonSetter)) {
                    acc.disabledSetters.add(method);
                } else if ((nativeSetter || Boolean.TRUE.equals(jacksonSetter))
                        && !isOverriddenByAny(method, acc.disabledSetters, rootType)) {
                    var params = method.getParameters();
                    if (!method.getModifiers().contains(Modifier.STATIC)
                            && params.size() == 2
                            && unannotatedTypeName(params.get(0).asType()).equals("java.lang.String")
                            && method.getReturnType().toString().equals("void")) {
                        acc.setterName = method.getSimpleName().toString();
                        acc.setterValueType = unannotatedTypeName(params.get(1).asType());
                    } else {
                        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                                "Any-setter must be a non-static void (String, T) method",
                                enclosed);
                        return false;
                    }
                }
            }
            if (acc.getterName == null) {
                boolean nativeGetter = enclosed.getAnnotation(JqAnyGetter.class) != null;
                Boolean jacksonGetter = nativeGetter ? null
                        : mirrorEnabledFlag(enclosed, "com.fasterxml.jackson.annotation.JsonAnyGetter");
                if (Boolean.FALSE.equals(jacksonGetter)) {
                    acc.disabledGetters.add(method);
                } else if ((nativeGetter || Boolean.TRUE.equals(jacksonGetter))
                        && !isOverriddenByAny(method, acc.disabledGetters, rootType)) {
                    String rt = method.getReturnType().toString();
                    if (!method.getModifiers().contains(Modifier.STATIC)
                            && method.getParameters().isEmpty()
                            && (rt.startsWith("java.util.Map")
                                || rt.equals("io.hyperfoil.tools.jjq.value.JqObject"))) {
                        acc.getterName = method.getSimpleName().toString();
                    } else {
                        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                                "Any-getter must be a non-static no-arg method returning Map<String, ?> or JqObject",
                                enclosed);
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean isOverriddenByAny(javax.lang.model.element.ExecutableElement candidate,
            java.util.List<javax.lang.model.element.ExecutableElement> overriders,
            TypeElement rootType) {
        for (var overrider : overriders) {
            if (processingEnv.getElementUtils().overrides(overrider, candidate, rootType)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tri-state check for a framework annotation with a boolean {@code enabled}
     * member (default {@code true}): {@link Boolean#TRUE} when present and
     * enabled, {@link Boolean#FALSE} when explicitly {@code enabled = false},
     * {@code null} when absent.
     */
    private static Boolean mirrorEnabledFlag(Element element, String annotationName) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString().equals(annotationName)) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("enabled")) {
                        return Boolean.parseBoolean(entry.getValue().getValue().toString());
                    }
                }
                return Boolean.TRUE;
            }
        }
        return null;
    }

    /**
     * The superclass as a {@code TypeElement}, or null at the top of the
     * chain ({@code java.lang.Object} has no methods of interest).
     * Implemented interfaces are enqueued separately (breadth-first) by the
     * caller; diamond defaults resolve first-found-wins.
     */
    private static TypeElement superclassOf(TypeElement type) {
        javax.lang.model.type.TypeMirror sup = type.getSuperclass();
        if (sup.getKind() != javax.lang.model.type.TypeKind.DECLARED) return null;
        Element element = ((javax.lang.model.type.DeclaredType) sup).asElement();
        if (!(element instanceof TypeElement superType)
                || superType.getQualifiedName().contentEquals("java.lang.Object")) {
            return null;
        }
        return superType;
    }

    /** Presence of a framework annotation by mirror (no framework dependency). */
    private static boolean hasMirrorAnnotation(Element element, String annotationName) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString().equals(annotationName)) return true;
        }
        return false;
    }

    /**
     * True if the type is a record. Records recurse into
     * {@code mapper.appendJson} in generated serializers: the canonical
     * constructor is guaranteed by the language and records are final,
     * so the runtime value is always mappable.
     */
    private boolean isRecordType(javax.lang.model.type.TypeMirror type) {
        javax.lang.model.element.Element element =
                processingEnv.getTypeUtils().asElement(type);
        return element != null
                && element.getKind() == javax.lang.model.element.ElementKind.RECORD;
    }

    /**
     * True if the type is a class or record carrying {@code @JqMapped}.
     * Such nested values recurse into {@code mapper.appendJson(Bytes)} in
     * generated serializers, which dispatches on the runtime class: a
     * generated mapping writes directly, anything else falls back to the
     * reflection path's tree with identical output. Enums, interfaces,
     * containers and scalars are excluded — they keep their dedicated
     * branches (an annotated enum still serializes by wire name).
     */
    private boolean isMappedNestedType(javax.lang.model.type.TypeMirror type) {
        if (type.getKind() != javax.lang.model.type.TypeKind.DECLARED) return false;
        javax.lang.model.element.Element element =
                processingEnv.getTypeUtils().asElement(type);
        if (element == null) return false;
        javax.lang.model.element.ElementKind kind = element.getKind();
        if (kind != javax.lang.model.element.ElementKind.CLASS
                && kind != javax.lang.model.element.ElementKind.RECORD) return false;
        return element.getAnnotation(JqMapped.class) != null;
    }

    /**
     * Whether a fully-qualified type name carries {@code @JqMapped} — the
     * code generator's element-type oracle for collection fields (the
     * TypeMirror of the element is not threaded through ComponentInfo).
     * Resolves through the compilation's type universe, so same-round and
     * already-compiled mapped types both answer correctly.
     */
    private boolean isMappedTypeName(String typeName) {
        if (typeName == null || typeName.indexOf('<') >= 0 || typeName.endsWith("[]")) return false;
        javax.lang.model.element.TypeElement element =
                processingEnv.getElementUtils().getTypeElement(typeName);
        return element != null && element.getAnnotation(JqMapped.class) != null;
    }

    /**
     * Wire table for a statically-plain enum type, or null: rows of
     * {@code [constant name, wire name]} in declaration order, where the
     * wire name is the constant's {@code @JqName} value or its own name.
     * Feeds the generated serializers' baked wire emission.
     *
     * <p>Statically plain means neither the enum type nor any constant
     * carries an annotation outside {@code @JqName} and {@code java.lang}
     * markers: bridge hooks ({@code @JsonValue} accessors,
     * {@code @JsonProperty} renames, compiled bindings) resolve wire forms
     * through the runtime mapper, and the bake must never diverge from
     * them. The runtime chain for annotation-free enums is exactly
     * wire-name-else-constant-name, which the bake reproduces.</p>
     */
    private java.util.List<String[]> resolveEnumWires(String typeName) {
        if (typeName == null || typeName.indexOf('<') >= 0 || typeName.endsWith("[]")) return null;
        javax.lang.model.element.TypeElement element =
                processingEnv.getElementUtils().getTypeElement(typeName);
        if (element == null
                || element.getKind() != javax.lang.model.element.ElementKind.ENUM) return null;
        if (!annotationsStaticallyPlain(element)) return null;
        // Method-level hooks matter as much as constant ones: @JsonValue
        // accessors and @JsonCreator factories live on methods, and the
        // runtime resolves them through the mapper — any non-plain
        // annotation anywhere in the enum keeps it on the runtime path.
        for (javax.lang.model.element.Element enclosed : element.getEnclosedElements()) {
            if (!annotationsStaticallyPlain(enclosed)) return null;
        }
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        for (javax.lang.model.element.Element enclosed : element.getEnclosedElements()) {
            if (enclosed.getKind() != javax.lang.model.element.ElementKind.ENUM_CONSTANT) continue;
            String constant = enclosed.getSimpleName().toString();
            JqName wire = enclosed.getAnnotation(JqName.class);
            String wireName = wire != null && !wire.value().isEmpty() ? wire.value() : constant;
            rows.add(new String[] {constant, wireName});
        }
        return rows.isEmpty() ? null : rows;
    }

    /**
     * Feature markers the generated mappings do not model yet (issue #291):
     * returns a human-readable reason when the type must stay on the
     * reflection path, or null. {@code @JsonRawValue}/{@code @JqRawValue}
     * change one property's wire form; a generated serializer that ignored
     * them would quote the pre-serialized fragment.
     */
    private String reflectionOnlyFeature(TypeElement type) {
        // The generated mapping sees only this type's own annotations, so
        // markers on the superclass chain or on creator/factory parameters
        // must disqualify generation too (review finding 6). Reference
        // linking is included: the generator models neither direction.
        // @JsonbVisibility selects properties through an arbitrary runtime
        // strategy over Field/Method objects, which cannot be baked at compile time.
        javax.lang.model.element.PackageElement pkg = processingEnv.getElementUtils()
                .getPackageOf(type);
        if (pkg != null && mirrorOf(pkg, JSONB_VISIBILITY) != null) {
            return "@JsonbVisibility";
        }
        if (pkg != null) {
            TypeMirror packageAdapter = jsonbTypeAdapterMirror(pkg);
            if (packageAdapter != null && jsonbAdapterApplies(packageAdapter, type.asType())) {
                return "@JsonbTypeAdapter";
            }
            if (mirrorOf(pkg, "jakarta.json.bind.annotation.JsonbTypeSerializer") != null) {
                return "@JsonbTypeSerializer";
            }
            if (mirrorOf(pkg, "jakarta.json.bind.annotation.JsonbTypeDeserializer") != null) {
                return "@JsonbTypeDeserializer";
            }
        }
        if (mirrorOf(type, JSONB_TYPE_INFO) != null) {
            return "@JsonbTypeInfo";
        }
        for (TypeElement level : hierarchyWithInterfaces(type)) {
            if (mirrorOf(level, JSONB_VISIBILITY) != null) return "@JsonbVisibility";
            if (mirrorOf(level, JSONB_TYPE_ADAPTER) != null) return "@JsonbTypeAdapter";
            if (mirrorOf(level, "jakarta.json.bind.annotation.JsonbTypeSerializer") != null) {
                return "@JsonbTypeSerializer";
            }
            if (mirrorOf(level, "jakarta.json.bind.annotation.JsonbTypeDeserializer") != null) {
                return "@JsonbTypeDeserializer";
            }
            String classMarker = reflectionOnlyTypeMarker(level);
            if (classMarker != null) return classMarker;
            for (javax.lang.model.element.Element enclosed : level.getEnclosedElements()) {
                String reason = reflectionOnlyMarker(enclosed);
                if (reason != null) return reason;
                if (enclosed instanceof javax.lang.model.element.ExecutableElement executable) {
                    for (javax.lang.model.element.VariableElement param
                            : executable.getParameters()) {
                        reason = reflectionOnlyMarker(param);
                        if (reason != null) return reason;
                    }
                }
            }
        }
        return null;
    }

    /** Class-level markers not modeled by generated mappings. */
    private static String reflectionOnlyTypeMarker(TypeElement level) {
        for (javax.lang.model.element.AnnotationMirror mirror : level.getAnnotationMirrors()) {
            String fqn = mirror.getAnnotationType().toString();
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonAutoDetect")) {
                var fv = mirrorMember(mirror, "fieldVisibility");
                if (fv != null) {
                    String vis = fv.getValue().toString();
                    if (!vis.equals("DEFAULT") && !vis.equals("PUBLIC_ONLY")) {
                        return "@JsonAutoDetect(fieldVisibility=" + vis + ")";
                    }
                }
            }
            if (fqn.endsWith(".JsonDeserialize")
                    && (mirrorMember(mirror, "as") != null || mirrorMember(mirror, "contentAs") != null)) {
                return "@JsonDeserialize(as/contentAs)";
            }
        }
        return null;
    }

    /** Marker on one element that the code generator does not model. */
    private static String reflectionOnlyMarker(javax.lang.model.element.Element element) {
        for (javax.lang.model.element.AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String fqn = mirror.getAnnotationType().toString();
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonRawValue")
                    || fqn.equals("io.hyperfoil.tools.jjq.mapper.JqRawValue")) {
                return "@JsonRawValue/@JqRawValue";
            }
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonUnwrapped")
                    || fqn.equals("io.hyperfoil.tools.jjq.mapper.JqUnwrapped")) {
                return "@JsonUnwrapped/@JqUnwrapped";
            }
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonManagedReference")
                    || fqn.equals("com.fasterxml.jackson.annotation.JsonBackReference")) {
                return "@JsonManagedReference/@JsonBackReference";
            }
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonValue")) {
                return "@JsonValue";
            }
            if (fqn.equals("com.fasterxml.jackson.annotation.JsonGetter")
                    || fqn.equals("com.fasterxml.jackson.annotation.JsonSetter")) {
                return "@JsonGetter/@JsonSetter";
            }
            if ((fqn.equals("com.fasterxml.jackson.annotation.JsonAnySetter")
                    || fqn.equals("com.fasterxml.jackson.annotation.JsonAnyGetter"))
                    && element.getKind() == ElementKind.FIELD) {
                return "@JsonAnySetter/@JsonAnyGetter on field";
            }
            if (fqn.equals("jakarta.json.bind.annotation.JsonbTypeSerializer")
                    || fqn.equals("jakarta.json.bind.annotation.JsonbTypeDeserializer")) {
                return "@JsonbTypeSerializer/@JsonbTypeDeserializer";
            }
            if (fqn.endsWith(".JsonDeserialize")
                    && (mirrorMember(mirror, "as") != null || mirrorMember(mirror, "contentAs") != null)) {
                return "@JsonDeserialize(as/contentAs)";
            }
        }
        return null;
    }

    /** No annotation outside {@code @JqName} and {@code java.lang} markers. */
    private static boolean annotationsStaticallyPlain(javax.lang.model.element.Element element) {
        for (javax.lang.model.element.AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String fqn = mirror.getAnnotationType().asElement().toString();
            if (fqn.equals("io.hyperfoil.tools.jjq.mapper.JqName")) continue;
            if (fqn.startsWith("java.lang.")) continue;
            return false;
        }
        return true;
    }
}
