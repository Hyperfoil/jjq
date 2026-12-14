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
import javax.tools.JavaFileObject;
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
public class JqMapperProcessor extends AbstractProcessor {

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
            }
        }

        // Generate one JqMappingRegistry per package
        for (var entry : mappingsByPackage.entrySet()) {
            generateRegistry(entry.getKey(), entry.getValue());
        }

        return true;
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
                String converterClass = resolveConverterClass(rc);
                if (converterClass != null && !validateConverter(rc, mappingPackage)) return null;
                String converterField = converterClass != null && !ignored
                        ? converterFieldFor(convFields, usedConvNames, converterClass)
                        : null;

                // Native @JqAccess wins over the bridged access (issue #113)
                String rcAccess = nativeAccess(rc);
                if (rcAccess == null) rcAccess = resolveJacksonAccess(rc, recordType);
                boolean rcSkipSer = classSkipSer || "WRITE_ONLY".equals(rcAccess);
                boolean rcSkipDeser = classSkipDeser || "READ_ONLY".equals(rcAccess);
                AdapterInfo adapter = resolveAdapterInfo(rc, rc.asType(), mappingPackage);
                if (adapter == null && rc.getAnnotation(JqAdapter.class) != null) return null;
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
                JqFormat.Spec compFormat = resolveFormatSpec(rc, recordType, typeName,
                        "'" + name + "' of " + recordType.getQualifiedName());
                Boolean compStringShape = resolveShapeFlag(rc, recordType, typeName,
                        rc.asType(), "'" + name + "' of " + recordType.getQualifiedName());
                if (compStringShape == null) return null;
                if (compFormat == null && hasPatternMarker(rc)
                        && !isNumberTypeName(typeName) && !isBooleanTypeName(typeName)) return null;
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
        JqOrder.Spec recordOrder = orderSpecFor(recordType);
        if (!validateOrderSpec(recordType, components, ComponentInfo::jsonName, recordOrder)) return null;
        String source = MappingCodeGenerator.generate(
                packageName, recordSourceName, recordQualifiedName, mappingClassName, components,
                recordAnyInfo, recordCreator, recordRequired, recordOrder,
                recordClassIgnored.deserIgnored(), this::isMappedTypeName,
                this::resolveEnumWires);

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
            // public-only) and no explicit opt-in (@JqField, or a bridge
            // rename on the field or an accessor) is not a property —
            // ClassMapping.forClass skips it silently, so binding or
            // serializing it through a reflection handle would diverge from
            // reflection (and previously crashed mapping init with
            // NoSuchFieldException or failed to compile). Inherited private
            // and cross-package protected fields stay bindable exactly when
            // the runtime binds them: public accessors, or the opt-in, plus
            // the F_ handle walk for reads/writes.
            if (!isPublic && annGetter == null && annSetter == null
                    && jqField == null && bridgedRename == null) {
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
            String converterClass = resolveConverterClass(field);
            if (converterClass != null && !validateConverter(field, mappingPackage)) return null;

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
                    || hasJacksonJsonIgnore(annGetter);
            boolean skipDeser = classSkipDeser
                    || "READ_ONLY".equals(fieldAccess)
                    || hasJacksonJsonIgnore(annSetter);
            AdapterInfo adapter = resolveAdapterInfo(field, field.asType(), mappingPackage);
            if (adapter == null && field.getAnnotation(JqAdapter.class) != null) return null;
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
            JqFormat.Spec propFormat = resolveFormatSpec(field, null, typeName,
                    "'" + name + "' of " + classType.getQualifiedName());
            Boolean propStringShape = resolveShapeFlag(field, null, typeName,
                    field.asType(), "'" + name + "' of " + classType.getQualifiedName());
            if (propStringShape == null) return null;
            if (propFormat == null && hasPatternMarker(field)
                    && !isNumberTypeName(typeName) && !isBooleanTypeName(typeName)) return null;
            // @JsonFormat on accessors (issue #286): the first pattern-
            // bearing spec wins, scanning getter then setter exactly like
            // the runtime resolveFormat (empty-pattern markers are skipped,
            // not final).
            if (propFormat == null) {
                for (Element fmtSource : new Element[] { annGetter, annSetter }) {
                    if (fmtSource == null) continue;
                    propFormat = resolveFormatSpec(fmtSource, null, typeName,
                            "'" + name + "' of " + classType.getQualifiedName());
                    if (propFormat == null && hasPatternMarker(fmtSource)
                            && !isNumberTypeName(typeName) && !isBooleanTypeName(typeName)) {
                        // Invalid accessor pattern is fatal like the field's
                        // (issue #286 review): resolveFormatSpec logged the
                        // error; bail instead of emitting unformatted.
                        return null;
                    }
                    if (propFormat != null) break;
                }
            }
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
        JqOrder.Spec pojoOrder = orderSpecFor(classType);
        if (!validateOrderSpec(classType, properties, PropertyInfo::jsonName, pojoOrder)) return null;
        String source = MappingCodeGenerator.generateForClass(
                packageName, classSourceName, classQualifiedName, mappingClassName, properties,
                pojoAnyInfo, pojoCreator, pojoBuilder, pojoRequired, pojoOrder,
                pojoClassIgnored.deserIgnored(), this::isMappedTypeName,
                this::resolveEnumWires);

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
        // Bridged @JsonInclude default (mirrors the reflection path, issue #107.2)
        String bridged = bridgeInclusion(type);
        return bridged != null ? bridged : "ALWAYS";
    }

    /**
     * Bridged inclusion for a class or field: Jackson {@code @JsonInclude(value)}
     * maps 1:1 onto {@code JqInclude.Include} names; unmapped constants
     * ({@code NON_ABSENT}, {@code CUSTOM}, ...) mean "no opinion" (null),
     * mirroring the bridge. An absent {@code value} member (annotation default)
     * also yields null.
     */
    private static String bridgeInclusion(Element element) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonInclude")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("value")) {
                        return switch (entry.getValue().getValue().toString()) {
                            case "ALWAYS", "NON_NULL", "NON_EMPTY", "NON_DEFAULT" ->
                                entry.getValue().getValue().toString();
                            default -> null;
                        };
                    }
                }
            }
        }
        return null;
    }

    /**
     * Bridged inclusion for a record component. {@code @JsonInclude} targets
     * fields (not components), so fall back to the same-named field's mirrors
     * (same fallback as the other Jackson mirrors), then the accessor —
     * generated models may carry it on getters only.
     */
    private static String bridgeInclusionForRecord(RecordComponentElement rc, TypeElement enclosing) {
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
     * Stringly-typed Jackson {@code @JsonAutoDetect} getter suppression (no Jackson dep).
     * Returns {@code {suppressGet, suppressIs}} for getter/isGetter visibility NONE.
     */
    private static boolean[] jacksonGetterSuppression(TypeElement type) {
        boolean[] result = {false, false};
        for (var mirror : type.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonAutoDetect")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    String member = entry.getKey().getSimpleName().toString();
                    String value = entry.getValue().getValue().toString();
                    if (member.equals("getterVisibility") && value.equals("NONE")) result[0] = true;
                    if (member.equals("isGetterVisibility") && value.equals("NONE")) result[1] = true;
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
                                java.util.Set<String> serIgnored) {
        static final ClassIgnored NONE = new ClassIgnored(java.util.Set.of(),
                java.util.Set.of(), java.util.Set.of());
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
                    if (member.equals("allowGetters")) {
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
        if (deser == null && ser == null) return ClassIgnored.NONE;
        // Intersection admission (issue #286 review): the runtime's per-bridge
        // ClassLevelIgnore vote reads its own deser/ser pair — a name in both
        // sets is a full drop.
        java.util.Set<String> both = deser != null && ser != null
                ? new java.util.LinkedHashSet<>(deser) : java.util.Set.of();
        if (deser != null && ser != null) both.retainAll(ser);
        return new ClassIgnored(
                both,
                deser != null ? deser : java.util.Set.of(),
                ser != null ? ser : java.util.Set.of());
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
        return renameFromMirrors(element.getAnnotationMirrors(),
                "jakarta.json.bind.annotation.JsonbProperty");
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
    private JqFormat.Spec resolveFormatSpec(Element element, TypeElement enclosing, String typeName,
                                            String fieldDesc) {
        String pattern = null;
        String timezone = "";
        String locale = "";
        boolean fromNative = false;
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.pattern().isEmpty()) {
            pattern = nativeAnn.pattern();
            timezone = nativeAnn.timezone();
            locale = nativeAnn.locale();
            fromNative = true;
        } else {
            String bridgedPattern = null;
            String bridgedTimezone = "";
            String bridgedLocale = "";
            for (Element source : formatSources(element, enclosing)) {
                String[] bridged = bridgeFormat(source);
                if (bridged != null) {
                    bridgedPattern = bridged[0];
                    bridgedTimezone = bridged[1];
                    bridgedLocale = bridged[2];
                    break;
                }
            }
            if (bridgedPattern != null) {
                pattern = bridgedPattern;
                timezone = bridgedTimezone;
                locale = bridgedLocale;
            }
        }
        if (pattern == null || pattern.isEmpty()) return null;
        if (!isTemporalDateName(typeName)) {
            if (!fromNative && (isNumberTypeName(typeName) || isBooleanTypeName(typeName))) {
                // Moot: Jackson ignores DecimalFormat patterns on numbers
                // and booleans — drop the pattern, keep the shape (if any).
                return null;
            }
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc
                            + "': patterns need a date/time type (Instant, LocalDate/Time/DateTime,"
                            + " OffsetDateTime, ZonedDateTime)",
                    element);
            return null;
        }
        try {
            io.hyperfoil.tools.jjq.mapper.TypeConverter.formatterFor(pattern, timezone, locale);
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "@JqFormat on '" + fieldDesc + "': invalid pattern or zone (" + e.getMessage() + ")",
                    element);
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
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.pattern().isEmpty()) return true;
        for (var mirror : element.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString()
                    .equals("com.fasterxml.jackson.annotation.JsonFormat")) continue;
            for (var entry : mirror.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().toString().equals("pattern")
                        && entry.getValue().getValue() instanceof String s
                        && !s.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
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
     * the bridge {@code @JsonPropertyOrder} mirror. Null when unconfigured
     * (declaration order).
     */
    private JqOrder.Spec orderSpecFor(TypeElement type) {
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
                if (member.equals("value") && value instanceof java.util.List<?> items) {
                    for (Object item : items) {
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
    private static String reflectionOnlyFeature(TypeElement type) {
        // The generated mapping sees only this type's own annotations, so
        // markers on the superclass chain or on creator/factory parameters
        // must disqualify generation too (review finding 6). Reference
        // linking is included: the generator models neither direction.
        for (TypeElement level = type; level != null; level = superclassOf(level)) {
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
