package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbBridge;
import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.SerializationSchema;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbGeneratedRegistry;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.Unremovable;
import io.quarkus.gizmo2.ClassOutput;
import io.quarkus.gizmo2.Const;
import io.quarkus.gizmo2.Expr;
import io.quarkus.gizmo2.Gizmo;
import io.quarkus.gizmo2.LocalVar;
import io.quarkus.gizmo2.creator.BlockCreator;
import io.quarkus.gizmo2.desc.ConstructorDesc;
import io.quarkus.gizmo2.desc.FieldDesc;
import io.quarkus.gizmo2.desc.MethodDesc;
import jakarta.inject.Singleton;
import jakarta.json.bind.JsonbConfig;
import org.jboss.logging.Logger;

import java.lang.constant.ClassDesc;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Build-time Gizmo 2 generator for JSON-B REST models when {@code jjq-quarkus}
 * coexists with {@code quarkus-rest-jsonb}.
 *
 * <p>Emits zero-reflection {@link GeneratedMapping} subclasses (direct getter
 * calls, packed {@link ByteOutput} key stores, JSON-B {@code NON_NULL} and
 * {@code .0} float/double semantics) and {@link DirectReader} subclasses
 * (document-order POJO setter binding plus {@code List<E>}/{@code E[]} wrappers),
 * wired via a generated {@link JjqJsonbGeneratedRegistry} singleton bean.
 * Activated at runtime only when {@link JsonbConfig} retains default mapping
 * semantics.</p>
 */
final class JsonbBytecodeGenerator {

    private static final Logger LOG = Logger.getLogger(JsonbBytecodeGenerator.class);
    static final String REGISTRY_IMPL_NAME =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbGeneratedRegistryImpl";

    private static final MethodDesc M_WRITE_BYTE =
            MethodDesc.of(ByteOutput.class, "writeByte", void.class, int.class);
    private static final MethodDesc M_WRITE_NULL =
            MethodDesc.of(ByteOutput.class, "writeNull", void.class);
    private static final MethodDesc M_WRITE_TRUE =
            MethodDesc.of(ByteOutput.class, "writeTrue", void.class);
    private static final MethodDesc M_WRITE_FALSE =
            MethodDesc.of(ByteOutput.class, "writeFalse", void.class);
    private static final MethodDesc M_WRITE_INT =
            MethodDesc.of(ByteOutput.class, "writeInt", void.class, int.class);
    private static final MethodDesc M_WRITE_LONG =
            MethodDesc.of(ByteOutput.class, "writeLong", void.class, long.class);
    private static final MethodDesc M_WRITE_DOUBLE =
            MethodDesc.of(ByteOutput.class, "writeDouble", void.class, double.class);
    private static final MethodDesc M_WRITE_JAVA_DOUBLE =
            MethodDesc.of(ByteOutput.class, "writeJavaDouble", void.class, double.class);
    private static final MethodDesc M_WRITE_JAVA_FLOAT =
            MethodDesc.of(ByteOutput.class, "writeJavaFloat", void.class, float.class);
    private static final MethodDesc M_WRITE_BIG_DECIMAL =
            MethodDesc.of(ByteOutput.class, "writeBigDecimal", void.class, java.math.BigDecimal.class);
    private static final MethodDesc M_WRITE_JAVA_BIG_DECIMAL =
            MethodDesc.of(ByteOutput.class, "writeJavaBigDecimal", void.class, java.math.BigDecimal.class);
    private static final MethodDesc M_WRITE_BIG_INTEGER =
            MethodDesc.of(ByteOutput.class, "writeBigInteger", void.class, java.math.BigInteger.class);
    private static final MethodDesc M_WRITE_UUID =
            MethodDesc.of(ByteOutput.class, "writeUuid", void.class, java.util.UUID.class);
    private static final MethodDesc M_WRITE_INSTANT =
            MethodDesc.of(ByteOutput.class, "writeInstant", void.class, java.time.Instant.class);
    private static final MethodDesc M_WRITE_LOCAL_DATE =
            MethodDesc.of(ByteOutput.class, "writeLocalDate", void.class, java.time.LocalDate.class);
    private static final MethodDesc M_WRITE_LOCAL_TIME =
            MethodDesc.of(ByteOutput.class, "writeLocalTime", void.class, java.time.LocalTime.class);
    private static final MethodDesc M_WRITE_LOCAL_DATE_TIME =
            MethodDesc.of(ByteOutput.class, "writeLocalDateTime", void.class, java.time.LocalDateTime.class);
    private static final MethodDesc M_WRITE_OFFSET_DATE_TIME =
            MethodDesc.of(ByteOutput.class, "writeOffsetDateTime", void.class, java.time.OffsetDateTime.class);
    private static final MethodDesc M_WRITE_ZONED_DATE_TIME =
            MethodDesc.of(ByteOutput.class, "writeZonedDateTime", void.class, java.time.ZonedDateTime.class);
    private static final MethodDesc M_WRITE_DURATION =
            MethodDesc.of(ByteOutput.class, "writeDuration", void.class, java.time.Duration.class);
    private static final MethodDesc M_WRITE_BASE64_BYTES =
            MethodDesc.of(ByteOutput.class, "writeBase64", void.class, byte[].class);
    private static final MethodDesc M_WRITE_BASE64_BUFFER =
            MethodDesc.of(ByteOutput.class, "writeBase64", void.class, java.nio.ByteBuffer.class);
    private static final MethodDesc M_WRITE_JSON_STRING =
            MethodDesc.of(ByteOutput.class, "writeJsonString", void.class, String.class);
    private static final MethodDesc M_WRITE_KEY4_1 =
            MethodDesc.of(ByteOutput.class, "writeKey4", void.class, int.class);
    private static final MethodDesc M_WRITE_KEY4_2 =
            MethodDesc.of(ByteOutput.class, "writeKey4", void.class, int.class, int.class, int.class);
    private static final MethodDesc M_WRITE_KEY8_1 =
            MethodDesc.of(ByteOutput.class, "writeKey8", void.class, long.class);
    private static final MethodDesc M_WRITE_KEY8_2 =
            MethodDesc.of(ByteOutput.class, "writeKey8", void.class, long.class, long.class, int.class);
    private static final MethodDesc M_WRITE_KEY_BYTES =
            MethodDesc.of(ByteOutput.class, "writeKey", void.class, byte[].class);
    private static final MethodDesc M_JSON_KEY_BYTES =
            MethodDesc.of(GeneratedMapping.class, "jsonKeyBytes", byte[].class, String.class);
    private static final MethodDesc M_JSON_KEY_PREFIXED_BYTES =
            MethodDesc.of(GeneratedMapping.class, "jsonKeyPrefixedBytes", byte[].class, String.class, char.class);

    private static final MethodDesc M_MAPPER_APPEND_BYTES =
            MethodDesc.of(JqMapper.class, "appendJsonBytes", void.class, Object.class, ByteOutput.class);
    private static final MethodDesc M_MAPPER_APPEND_ARRAY_BYTES =
            MethodDesc.of(JqMapper.class, "appendJsonArrayBytes", void.class, Collection.class, ByteOutput.class);
    private static final MethodDesc M_MAPPER_APPEND_MAP_BYTES =
            MethodDesc.of(JqMapper.class, "appendJsonMapBytes", void.class, Map.class, ByteOutput.class);
    private static final MethodDesc M_MAPPER_APPEND_SB =
            MethodDesc.of(JqMapper.class, "appendJson", void.class, Object.class, StringBuilder.class);

    private static final MethodDesc M_SB_APPEND_CHAR =
            MethodDesc.of(StringBuilder.class, "append", StringBuilder.class, char.class);
    private static final MethodDesc M_SB_APPEND_STR =
            MethodDesc.of(StringBuilder.class, "append", StringBuilder.class, String.class);
    private static final MethodDesc M_SB_APPEND_LONG =
            MethodDesc.of(StringBuilder.class, "append", StringBuilder.class, long.class);
    private static final MethodDesc M_SB_APPEND_INT =
            MethodDesc.of(StringBuilder.class, "append", StringBuilder.class, int.class);
    private static final MethodDesc M_SB_APPEND_BOOL =
            MethodDesc.of(StringBuilder.class, "append", StringBuilder.class, boolean.class);
    private static final MethodDesc M_JQV_APPEND_STR_SB =
            MethodDesc.of(JqValues.class, "appendJsonString", void.class, StringBuilder.class, String.class);
    private static final MethodDesc M_JQV_APPEND_JAVA_DOUBLE_SB =
            MethodDesc.of(JqValues.class, "appendJavaDouble", void.class, StringBuilder.class, double.class);
    private static final MethodDesc M_JQV_APPEND_JAVA_FLOAT_SB =
            MethodDesc.of(JqValues.class, "appendJavaFloat", void.class, StringBuilder.class, float.class);
    private static final MethodDesc M_JQV_APPEND_JSON_DOUBLE_SB =
            MethodDesc.of(JqValues.class, "appendJsonDouble", void.class, StringBuilder.class, double.class);
    private static final MethodDesc M_JQV_APPEND_JSON_DECIMAL_SB =
            MethodDesc.of(JqValues.class, "appendJsonDecimal", void.class, StringBuilder.class, java.math.BigDecimal.class);

    private static final MethodDesc M_REFLECTIVE_FROM =
            MethodDesc.of(GeneratedMapping.class, "reflectiveFromJqValue",
                    Object.class, JqMapper.class, Class.class, JqValue.class);
    private static final MethodDesc M_REFLECTIVE_TO =
            MethodDesc.of(GeneratedMapping.class, "reflectiveToJqValue",
                    JqValue.class, JqMapper.class, Class.class, Object.class);
    private static final MethodDesc M_OBJ_TO_STRING =
            MethodDesc.of(Object.class, "toString", String.class);
    private static final MethodDesc M_CHAR_TO_STRING =
            MethodDesc.of(String.class, "valueOf", String.class, char.class);
    private static final MethodDesc M_OPT_IS_PRESENT =
            MethodDesc.of(Optional.class, "isPresent", boolean.class);
    private static final MethodDesc M_OPT_GET =
            MethodDesc.of(Optional.class, "get", Object.class);

    private JsonbBytecodeGenerator() {}

    static String mappingClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_JjqJsonbMapping";
    }

    static String directReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_JsonbDirectReader";
    }

    static String directListReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_JsonbListDirectReader";
    }

    static String directArrayReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_JsonbArrayDirectReader";
    }

    /**
     * Generate JSON-B serialization mappings, direct readers, and the
     * {@link JjqJsonbGeneratedRegistry} singleton bean for discovered REST
     * models. Returns {@code true} if at least one fast-path class was emitted.
     */
    static boolean generate(RestModelDiscovery.Result restModels,
                            ClassOutput output, ClassLoader cl) {
        if (restModels == null || restModels.allModelTypes().isEmpty()) {
            return false;
        }
        JjqJsonbBridge bridge = new JjqJsonbBridge(new JsonbConfig(), null);
        JqMapper probe = JqMapper.builder()
                .bridge(bridge)
                .generatedMappingsEnabled(false)
                .inclusion(JqInclude.Include.NON_NULL)
                .sortPropertiesAlphabetically(false)
                .build();

        List<String> mappingClasses = new ArrayList<>();
        for (String className : restModels.allModelTypes()) {
            Class<?> type = loadClass(className, cl);
            if (type == null || !isAccessibleFromPackage(type)) continue;
            SerializationSchema schema;
            try {
                schema = probe.serializationSchemaFor(type);
            } catch (JqMapperException | LinkageError e) {
                continue;
            }
            if (!schema.eligibleForDirectMapping()) continue;
            try {
                String generatedName = mappingClassNameFor(className);
                emitMapping(output, generatedName, schema);
                mappingClasses.add(generatedName);
            } catch (RuntimeException e) {
                LOG.debugf("jjq-jsonb: skipping generated mapping for %s: %s",
                        className, e.getMessage());
            }
        }

        // Direct readers for discovered request bodies, List<E>, and E[].
        Set<String> listRequests = restModels.readListElementTypes();
        Set<String> arrayRequests = restModels.readArrayElementTypes();
        Set<String> requests = new LinkedHashSet<>(restModels.readBodyTypes());
        requests.addAll(listRequests);
        requests.addAll(arrayRequests);

        List<String> readerClasses = new ArrayList<>();
        Map<Class<?>, String> listReaderClasses = new LinkedHashMap<>();
        Map<Class<?>, String> arrayReaderClasses = new LinkedHashMap<>();
        Set<String> generatedReaders = new LinkedHashSet<>();
        Set<String> failedReaders = new LinkedHashSet<>();

        for (String className : requests) {
            Class<?> type = loadClass(className, cl);
            if (type == null || !isAccessibleFromPackage(type)) continue;
            BindingSchema schema;
            try {
                schema = probe.bindingSchemaFor(type);
            } catch (JqMapperException | LinkageError e) {
                continue;
            }
            if (!schema.eligibleForDirectReader()) continue;

            boolean helpersOk = true;
            for (Class<?> helper : JjqProcessor.nestedHelperTypes(type, schema, probe)) {
                String helperReader = directReaderClassNameFor(helper.getName());
                if (generatedReaders.contains(helperReader) || failedReaders.contains(helperReader)) {
                    if (failedReaders.contains(helperReader)) helpersOk = false;
                    continue;
                }
                try {
                    JjqProcessor.generateDirectReader(output, helper,
                            probe.bindingSchemaFor(helper),
                            JsonbBytecodeGenerator::directReaderClassNameFor);
                    generatedReaders.add(helperReader);
                } catch (IllegalArgumentException e) {
                    failedReaders.add(helperReader);
                    helpersOk = false;
                    break;
                }
            }
            if (!helpersOk) continue;

            String reader = directReaderClassNameFor(className);
            try {
                if (!generatedReaders.contains(reader)) {
                    JjqProcessor.generateDirectReader(output, type, schema,
                            JsonbBytecodeGenerator::directReaderClassNameFor);
                    generatedReaders.add(reader);
                }
            } catch (IllegalArgumentException e) {
                LOG.debugf("jjq-jsonb: skipping direct reader for %s: %s",
                        className, e.getMessage());
                continue;
            }
            readerClasses.add(reader);
            if (listRequests.contains(className)) {
                String listReader = directListReaderClassNameFor(className);
                JjqProcessor.generateDirectListReader(output, type, reader, listReader);
                listReaderClasses.put(type, listReader);
            }
            if (arrayRequests.contains(className)) {
                String arrayReader = directArrayReaderClassNameFor(className);
                JjqProcessor.generateDirectArrayReader(output, type, reader, arrayReader);
                arrayReaderClasses.put(type, arrayReader);
            }
        }

        if (mappingClasses.isEmpty() && readerClasses.isEmpty()
                && listReaderClasses.isEmpty() && arrayReaderClasses.isEmpty()) {
            return false;
        }
        emitRegistryBean(output, mappingClasses, readerClasses,
                listReaderClasses, arrayReaderClasses);
        LOG.infof("jjq: generated JSON-B fast paths (%d mappings, %d direct readers, %d list readers, %d array readers)",
                mappingClasses.size(), readerClasses.size(),
                listReaderClasses.size(), arrayReaderClasses.size());
        return true;
    }

    private static Class<?> loadClass(String className, ClassLoader cl) {
        try {
            return Class.forName(className, false, cl);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static boolean isAccessibleFromPackage(Class<?> type) {
        if (Modifier.isPrivate(type.getModifiers())) return false;
        String pkg = type.getPackageName();
        return !pkg.startsWith("java.") && !pkg.startsWith("javax.")
                && !pkg.startsWith("jakarta.") && !pkg.startsWith("jdk.")
                && !pkg.startsWith("sun.");
    }

    static void emitMapping(ClassOutput output, String generatedName,
                            SerializationSchema schema) {
        Class<?> type = schema.targetType();
        List<SerializationSchema.Field> fields = schema.fields();
        boolean allAlways = true;
        for (SerializationSchema.Field f : fields) {
            if (!f.javaType().isPrimitive() && f.inclusion() != JqInclude.Include.ALWAYS) {
                allAlways = false;
                break;
            }
        }
        boolean fused = allAlways && !fields.isEmpty();

        // Precompute key byte encodings and determine which keys exceed 16 bytes
        // (or are < 4 bytes) and need an instance byte[] field.
        byte[][] keyBytes = new byte[fields.size()][];
        for (int i = 0; i < fields.size(); i++) {
            keyBytes[i] = fused
                    ? jsonKeyPrefixedBytes(fields.get(i).wireName(), i == 0 ? '{' : ',')
                    : jsonKeyBytes(fields.get(i).wireName());
        }

        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(generatedName, cc -> {
            cc.extends_(GeneratedMapping.class);
            FieldDesc[] fallbackKeyFields = new FieldDesc[fields.size()];
            for (int i = 0; i < fields.size(); i++) {
                int len = keyBytes[i].length;
                if (len < 4 || len > 16) {
                    fallbackKeyFields[i] = cc.field("k_" + i, fc -> fc.setType(byte[].class));
                }
            }
            cc.constructor(mc -> mc.body(bc -> {
                bc.invokeSpecial(ConstructorDesc.of(GeneratedMapping.class), mc.this_());
                for (int i = 0; i < fields.size(); i++) {
                    if (fallbackKeyFields[i] != null) {
                        Expr bytesExpr = fused
                                ? bc.invokeStatic(M_JSON_KEY_PREFIXED_BYTES,
                                        List.of(Const.of(fields.get(i).wireName()),
                                                Const.of(i == 0 ? '{' : ',')))
                                : bc.invokeStatic(M_JSON_KEY_BYTES,
                                        List.of(Const.of(fields.get(i).wireName())));
                        bc.set(mc.this_().field(fallbackKeyFields[i]), bytesExpr);
                    }
                }
                bc.return_();
            }));

            cc.method("type", mc -> {
                mc.returning(Class.class);
                mc.body(bc -> bc.return_(Const.of(type)));
            });

            cc.method("isFlatScalar", mc -> {
                mc.returning(boolean.class);
                mc.body(bc -> bc.return_(Const.of(schema.flatScalar())));
            });

            cc.method("fromJqValue", mc -> {
                mc.returning(Object.class);
                var input = mc.parameter("input", JqValue.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(M_REFLECTIVE_FROM,
                        List.of(mapper, Const.of(type), input))));
            });

            cc.method("toJqValue", mc -> {
                mc.returning(JqValue.class);
                var instance = mc.parameter("instance", Object.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(M_REFLECTIVE_TO,
                        List.of(mapper, Const.of(type), instance))));
            });

            // Hot UTF-8 byte serialization path
            cc.method("appendJsonBytes", mc -> {
                mc.returning(void.class);
                var rawObj = mc.parameter("instance", Object.class);
                var out = mc.parameter("out", ByteOutput.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar obj = bc.localVar("obj", bc.cast(rawObj, type));
                    if (fused) {
                        for (int i = 0; i < fields.size(); i++) {
                            SerializationSchema.Field f = fields.get(i);
                            emitKeyBytes(bc, out, mc.this_(), keyBytes[i], fallbackKeyFields[i]);
                            LocalVar val = bc.localVar("v" + i, readField(bc, obj, f));
                            emitValueBytes(bc, out, mapper, f, val,
                                    schema.preserveFloatingDecimal(), false);
                        }
                        bc.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) '}'));
                        bc.return_();
                        return;
                    }
                    bc.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) '{'));
                    LocalVar sep = bc.localVar("sep", false);
                    for (int i = 0; i < fields.size(); i++) {
                        final int fi = i;
                        final SerializationSchema.Field f = fields.get(i);
                        final boolean checkSep = i > 0;
                        final boolean updateSep = i < fields.size() - 1;
                        LocalVar val = bc.localVar("v" + i, readField(bc, obj, f));
                        if (f.javaType().isPrimitive()) {
                            if (checkSep) {
                                bc.if_(sep, t -> t.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) ',')));
                            }
                            emitKeyBytes(bc, out, mc.this_(), keyBytes[fi], fallbackKeyFields[fi]);
                            emitValueBytes(bc, out, mapper, f, val,
                                    schema.preserveFloatingDecimal(), true);
                            if (updateSep) bc.set(sep, Const.of(true));
                        } else if (f.inclusion() == JqInclude.Include.ALWAYS) {
                            if (checkSep) {
                                bc.if_(sep, t -> t.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) ',')));
                            }
                            emitKeyBytes(bc, out, mc.this_(), keyBytes[fi], fallbackKeyFields[fi]);
                            emitValueBytes(bc, out, mapper, f, val,
                                    schema.preserveFloatingDecimal(), false);
                            if (updateSep) bc.set(sep, Const.of(true));
                        } else if (f.kind() == TypeConverter.Kind.OPTIONAL) {
                            bc.if_(bc.isNotNull(val), nn -> nn.if_(
                                    nn.invokeVirtual(M_OPT_IS_PRESENT, val), p -> {
                                        if (checkSep) {
                                            p.if_(sep, t -> t.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) ',')));
                                        }
                                        emitKeyBytes(p, out, mc.this_(), keyBytes[fi], fallbackKeyFields[fi]);
                                        p.invokeVirtual(M_MAPPER_APPEND_BYTES, mapper,
                                                p.invokeVirtual(M_OPT_GET, val), out);
                                        if (updateSep) p.set(sep, Const.of(true));
                                    }));
                        } else {
                            bc.if_(bc.isNotNull(val), nn -> {
                                if (checkSep) {
                                    nn.if_(sep, t -> t.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) ',')));
                                }
                                emitKeyBytes(nn, out, mc.this_(), keyBytes[fi], fallbackKeyFields[fi]);
                                emitValueBytes(nn, out, mapper, f, val,
                                        schema.preserveFloatingDecimal(), true);
                                if (updateSep) nn.set(sep, Const.of(true));
                            });
                        }
                    }
                    bc.invokeVirtual(M_WRITE_BYTE, out, Const.of((int) '}'));
                    bc.return_();
                });
            });

            // StringBuilder serialization path
            cc.method("appendJson", mc -> {
                mc.returning(void.class);
                var rawObj = mc.parameter("instance", Object.class);
                var sb = mc.parameter("sb", StringBuilder.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar obj = bc.localVar("obj", bc.cast(rawObj, type));
                    if (fused) {
                        for (int i = 0; i < fields.size(); i++) {
                            SerializationSchema.Field f = fields.get(i);
                            String key = jsonKeyPrefixed(
                                    f.wireName(), i == 0 ? '{' : ',');
                            bc.invokeVirtual(M_SB_APPEND_STR, sb, Const.of(key));
                            LocalVar val = bc.localVar("v" + i, readField(bc, obj, f));
                            emitValueSb(bc, sb, mapper, f, val,
                                    schema.preserveFloatingDecimal(), false);
                        }
                        bc.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of('}'));
                        bc.return_();
                        return;
                    }
                    bc.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of('{'));
                    LocalVar sep = bc.localVar("sep", false);
                    for (int i = 0; i < fields.size(); i++) {
                        final SerializationSchema.Field f = fields.get(i);
                        final String key = jsonKey(f.wireName());
                        final boolean checkSep = i > 0;
                        final boolean updateSep = i < fields.size() - 1;
                        LocalVar val = bc.localVar("v" + i, readField(bc, obj, f));
                        if (f.javaType().isPrimitive()) {
                            if (checkSep) {
                                bc.if_(sep, t -> t.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of(',')));
                            }
                            bc.invokeVirtual(M_SB_APPEND_STR, sb, Const.of(key));
                            emitValueSb(bc, sb, mapper, f, val,
                                    schema.preserveFloatingDecimal(), true);
                            if (updateSep) bc.set(sep, Const.of(true));
                        } else if (f.inclusion() == JqInclude.Include.ALWAYS) {
                            if (checkSep) {
                                bc.if_(sep, t -> t.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of(',')));
                            }
                            bc.invokeVirtual(M_SB_APPEND_STR, sb, Const.of(key));
                            emitValueSb(bc, sb, mapper, f, val,
                                    schema.preserveFloatingDecimal(), false);
                            if (updateSep) bc.set(sep, Const.of(true));
                        } else if (f.kind() == TypeConverter.Kind.OPTIONAL) {
                            bc.if_(bc.isNotNull(val), nn -> nn.if_(
                                    nn.invokeVirtual(M_OPT_IS_PRESENT, val), p -> {
                                        if (checkSep) {
                                            p.if_(sep, t -> t.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of(',')));
                                        }
                                        p.invokeVirtual(M_SB_APPEND_STR, sb, Const.of(key));
                                        p.invokeVirtual(M_MAPPER_APPEND_SB, mapper,
                                                p.invokeVirtual(M_OPT_GET, val), sb);
                                        if (updateSep) p.set(sep, Const.of(true));
                                    }));
                        } else {
                            bc.if_(bc.isNotNull(val), nn -> {
                                if (checkSep) {
                                    nn.if_(sep, t -> t.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of(',')));
                                }
                                nn.invokeVirtual(M_SB_APPEND_STR, sb, Const.of(key));
                                emitValueSb(nn, sb, mapper, f, val,
                                        schema.preserveFloatingDecimal(), true);
                                if (updateSep) nn.set(sep, Const.of(true));
                            });
                        }
                    }
                    bc.invokeVirtual(M_SB_APPEND_CHAR, sb, Const.of('}'));
                    bc.return_();
                });
            });
        });
    }

    private static Expr readField(BlockCreator bc, Expr obj, SerializationSchema.Field f) {
        if (f.getter() != null) {
            return bc.invokeVirtual(MethodDesc.of(f.getter()), obj);
        }
        return bc.get(obj.field(FieldDesc.of(f.field())));
    }

    private static void emitKeyBytes(BlockCreator bc, Expr out, Expr self,
                                     byte[] keyBytes, FieldDesc fallbackField) {
        int len = keyBytes.length;
        if (len == 4) {
            bc.invokeVirtual(M_WRITE_KEY4_1, out, Const.of(packIntBE(keyBytes, 0)));
        } else if (len >= 5 && len <= 7) {
            bc.invokeVirtual(M_WRITE_KEY4_2, out,
                    Const.of(packIntBE(keyBytes, 0)),
                    Const.of(packIntBE(keyBytes, len - 4)),
                    Const.of(len));
        } else if (len == 8) {
            bc.invokeVirtual(M_WRITE_KEY8_1, out, Const.of(packLongBE(keyBytes, 0)));
        } else if (len >= 9 && len <= 16) {
            bc.invokeVirtual(M_WRITE_KEY8_2, out,
                    Const.of(packLongBE(keyBytes, 0)),
                    Const.of(packLongBE(keyBytes, len - 8)),
                    Const.of(len));
        } else {
            bc.invokeVirtual(M_WRITE_KEY_BYTES, out, bc.get(self.field(fallbackField)));
        }
    }

    private static void emitValueBytes(BlockCreator bc, Expr out, Expr mapper,
                                       SerializationSchema.Field f, LocalVar val,
                                       boolean preserveFloat, boolean knownNonNull) {
        if (!knownNonNull && !f.javaType().isPrimitive()) {
            bc.ifElse(bc.isNull(val),
                    t -> t.invokeVirtual(M_WRITE_NULL, out),
                    e -> emitNonNullValueBytes(e, out, mapper, f, val, preserveFloat));
            return;
        }
        emitNonNullValueBytes(bc, out, mapper, f, val, preserveFloat);
    }

    private static void emitNonNullValueBytes(BlockCreator bc, Expr out, Expr mapper,
                                              SerializationSchema.Field f, LocalVar val,
                                              boolean preserveFloat) {
        Class<?> jt = f.javaType();
        switch (f.kind()) {
            case STRING -> bc.invokeVirtual(M_WRITE_JSON_STRING, out, val);
            case BOOLEAN -> {
                Expr b = jt == boolean.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Boolean.class, "booleanValue", boolean.class), val);
                bc.ifElse(b,
                        t -> t.invokeVirtual(M_WRITE_TRUE, out),
                        e -> e.invokeVirtual(M_WRITE_FALSE, out));
            }
            case INT -> {
                Expr v = jt == int.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Integer.class, "intValue", int.class), val);
                bc.invokeVirtual(M_WRITE_INT, out, v);
            }
            case LONG -> {
                Expr v = jt == long.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Long.class, "longValue", long.class), val);
                bc.invokeVirtual(M_WRITE_LONG, out, v);
            }
            case SHORT -> {
                Expr v = jt == short.class
                        ? bc.cast(val, int.class)
                        : bc.cast(bc.invokeVirtual(MethodDesc.of(Short.class, "shortValue", short.class), val),
                                int.class);
                bc.invokeVirtual(M_WRITE_INT, out, v);
            }
            case BYTE -> {
                Expr v = jt == byte.class
                        ? bc.cast(val, int.class)
                        : bc.cast(bc.invokeVirtual(MethodDesc.of(Byte.class, "byteValue", byte.class), val),
                                int.class);
                bc.invokeVirtual(M_WRITE_INT, out, v);
            }
            case DOUBLE -> {
                Expr d = jt == double.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Double.class, "doubleValue", double.class), val);
                bc.invokeVirtual(preserveFloat ? M_WRITE_JAVA_DOUBLE : M_WRITE_DOUBLE, out, d);
            }
            case FLOAT -> {
                Expr fl = jt == float.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Float.class, "floatValue", float.class), val);
                if (preserveFloat) {
                    bc.invokeVirtual(M_WRITE_JAVA_FLOAT, out, fl);
                } else {
                    bc.invokeVirtual(M_WRITE_DOUBLE, out, bc.cast(fl, double.class));
                }
            }
            case CHAR -> {
                Expr ch = jt == char.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Character.class, "charValue", char.class), val);
                bc.invokeVirtual(M_WRITE_JSON_STRING, out,
                        bc.invokeStatic(M_CHAR_TO_STRING, List.of(ch)));
            }
            case BIG_DECIMAL ->
                    bc.invokeVirtual(preserveFloat ? M_WRITE_JAVA_BIG_DECIMAL : M_WRITE_BIG_DECIMAL, out, val);
            case BIG_INTEGER ->
                    bc.invokeVirtual(M_WRITE_BIG_INTEGER, out, val);
            case UUID -> bc.invokeVirtual(M_WRITE_UUID, out, val);
            case INSTANT -> bc.invokeVirtual(M_WRITE_INSTANT, out, val);
            case LOCAL_DATE -> bc.invokeVirtual(M_WRITE_LOCAL_DATE, out, val);
            case LOCAL_TIME -> bc.invokeVirtual(M_WRITE_LOCAL_TIME, out, val);
            case LOCAL_DATE_TIME -> bc.invokeVirtual(M_WRITE_LOCAL_DATE_TIME, out, val);
            case OFFSET_DATE_TIME -> bc.invokeVirtual(M_WRITE_OFFSET_DATE_TIME, out, val);
            case ZONED_DATE_TIME -> bc.invokeVirtual(M_WRITE_ZONED_DATE_TIME, out, val);
            case DURATION -> bc.invokeVirtual(M_WRITE_DURATION, out, val);
            case BYTE_ARRAY -> bc.invokeVirtual(M_WRITE_BASE64_BYTES, out, val);
            case BYTE_BUFFER -> bc.invokeVirtual(M_WRITE_BASE64_BUFFER, out, val);
            case YEAR, YEAR_MONTH, MONTH_DAY, OFFSET_TIME, PERIOD,
                 ZONE_ID, ZONE_OFFSET, URI, URL ->
                    bc.invokeVirtual(M_WRITE_JSON_STRING, out,
                            bc.invokeVirtual(M_OBJ_TO_STRING, val));
            case LIST, SET -> {
                if (Collection.class.isAssignableFrom(jt)) {
                    bc.invokeVirtual(M_MAPPER_APPEND_ARRAY_BYTES, mapper, val, out);
                } else {
                    bc.invokeVirtual(M_MAPPER_APPEND_BYTES, mapper, val, out);
                }
            }
            case MAP -> bc.invokeVirtual(M_MAPPER_APPEND_MAP_BYTES, mapper, val, out);
            case OPTIONAL -> bc.ifElse(bc.invokeVirtual(M_OPT_IS_PRESENT, val),
                    p -> p.invokeVirtual(M_MAPPER_APPEND_BYTES, mapper,
                            p.invokeVirtual(M_OPT_GET, val), out),
                    a -> a.invokeVirtual(M_WRITE_NULL, out));
            default -> bc.invokeVirtual(M_MAPPER_APPEND_BYTES, mapper, val, out);
        }
    }

    private static void emitValueSb(BlockCreator bc, Expr sb, Expr mapper,
                                    SerializationSchema.Field f, LocalVar val,
                                    boolean preserveFloat, boolean knownNonNull) {
        if (!knownNonNull && !f.javaType().isPrimitive()) {
            bc.ifElse(bc.isNull(val),
                    t -> t.invokeVirtual(M_SB_APPEND_STR, sb, Const.of("null")),
                    e -> emitNonNullValueSb(e, sb, mapper, f, val, preserveFloat));
            return;
        }
        emitNonNullValueSb(bc, sb, mapper, f, val, preserveFloat);
    }

    private static void emitNonNullValueSb(BlockCreator bc, Expr sb, Expr mapper,
                                           SerializationSchema.Field f, LocalVar val,
                                           boolean preserveFloat) {
        Class<?> jt = f.javaType();
        switch (f.kind()) {
            case STRING -> bc.invokeStatic(M_JQV_APPEND_STR_SB, List.of(sb, val));
            case BOOLEAN -> {
                Expr b = jt == boolean.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Boolean.class, "booleanValue", boolean.class), val);
                bc.invokeVirtual(M_SB_APPEND_BOOL, sb, b);
            }
            case INT -> {
                Expr v = jt == int.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Integer.class, "intValue", int.class), val);
                bc.invokeVirtual(M_SB_APPEND_INT, sb, v);
            }
            case LONG -> {
                Expr v = jt == long.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Long.class, "longValue", long.class), val);
                bc.invokeVirtual(M_SB_APPEND_LONG, sb, v);
            }
            case SHORT -> {
                Expr v = jt == short.class
                        ? bc.cast(val, int.class)
                        : bc.cast(bc.invokeVirtual(MethodDesc.of(Short.class, "shortValue", short.class), val),
                                int.class);
                bc.invokeVirtual(M_SB_APPEND_INT, sb, v);
            }
            case BYTE -> {
                Expr v = jt == byte.class
                        ? bc.cast(val, int.class)
                        : bc.cast(bc.invokeVirtual(MethodDesc.of(Byte.class, "byteValue", byte.class), val),
                                int.class);
                bc.invokeVirtual(M_SB_APPEND_INT, sb, v);
            }
            case DOUBLE -> {
                Expr d = jt == double.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Double.class, "doubleValue", double.class), val);
                bc.invokeStatic(preserveFloat ? M_JQV_APPEND_JAVA_DOUBLE_SB : M_JQV_APPEND_JSON_DOUBLE_SB,
                        List.of(sb, d));
            }
            case FLOAT -> {
                Expr fl = jt == float.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Float.class, "floatValue", float.class), val);
                if (preserveFloat) {
                    bc.invokeStatic(M_JQV_APPEND_JAVA_FLOAT_SB, List.of(sb, fl));
                } else {
                    bc.invokeStatic(M_JQV_APPEND_JSON_DOUBLE_SB, List.of(sb, bc.cast(fl, double.class)));
                }
            }
            case CHAR -> {
                Expr ch = jt == char.class
                        ? val
                        : bc.invokeVirtual(MethodDesc.of(Character.class, "charValue", char.class), val);
                bc.invokeStatic(M_JQV_APPEND_STR_SB,
                        List.of(sb, bc.invokeStatic(M_CHAR_TO_STRING, List.of(ch))));
            }
            case BIG_DECIMAL -> {
                if (preserveFloat) {
                    bc.invokeVirtual(M_SB_APPEND_STR, sb, bc.invokeVirtual(M_OBJ_TO_STRING, val));
                } else {
                    bc.invokeStatic(M_JQV_APPEND_JSON_DECIMAL_SB, List.of(sb, val));
                }
            }
            case BIG_INTEGER ->
                    bc.invokeVirtual(M_SB_APPEND_STR, sb, bc.invokeVirtual(M_OBJ_TO_STRING, val));
            case INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
                 OFFSET_DATE_TIME, ZONED_DATE_TIME, YEAR, YEAR_MONTH,
                 MONTH_DAY, OFFSET_TIME, UUID, DURATION, PERIOD,
                 ZONE_ID, ZONE_OFFSET, URI, URL ->
                    bc.invokeStatic(M_JQV_APPEND_STR_SB,
                            List.of(sb, bc.invokeVirtual(M_OBJ_TO_STRING, val)));
            case OPTIONAL -> bc.ifElse(bc.invokeVirtual(M_OPT_IS_PRESENT, val),
                    p -> p.invokeVirtual(M_MAPPER_APPEND_SB, mapper,
                            p.invokeVirtual(M_OPT_GET, val), sb),
                    a -> a.invokeVirtual(M_SB_APPEND_STR, sb, Const.of("null")));
            default -> bc.invokeVirtual(M_MAPPER_APPEND_SB, mapper, val, sb);
        }
    }

    private static void emitRegistryBean(ClassOutput output,
                                         List<String> mappingClasses,
                                         List<String> readerClasses,
                                         Map<Class<?>, String> listReaderClasses,
                                         Map<Class<?>, String> arrayReaderClasses) {
        MethodDesc mListAdd = MethodDesc.of(ArrayList.class, "add", boolean.class, Object.class);
        MethodDesc mListCopy = MethodDesc.of(List.class, "copyOf", List.class, Collection.class);
        MethodDesc mMapPut = MethodDesc.of(LinkedHashMap.class, "put", Object.class, Object.class, Object.class);
        MethodDesc mMapCopy = MethodDesc.of(Map.class, "copyOf", Map.class, Map.class);

        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(REGISTRY_IMPL_NAME, cc -> {
            cc.implements_(JjqJsonbGeneratedRegistry.class);
            cc.addAnnotation(Singleton.class);
            cc.addAnnotation(Unremovable.class);
            cc.defaultConstructor();

            cc.method("mappings", mc -> {
                mc.returning(List.class);
                mc.body(bc -> {
                    LocalVar list = bc.localVar("list", bc.new_(
                            ConstructorDesc.of(ArrayList.class, int.class),
                            Const.of(mappingClasses.size())));
                    for (String cls : mappingClasses) {
                        bc.invokeVirtual(mListAdd, list, bc.new_(ConstructorDesc.of(ClassDesc.of(cls))));
                    }
                    bc.return_(bc.invokeStatic(mListCopy, List.of(list)));
                });
            });

            cc.method("directReaders", mc -> {
                mc.returning(List.class);
                mc.body(bc -> {
                    LocalVar list = bc.localVar("list", bc.new_(
                            ConstructorDesc.of(ArrayList.class, int.class),
                            Const.of(readerClasses.size())));
                    for (String cls : readerClasses) {
                        bc.invokeVirtual(mListAdd, list, bc.new_(ConstructorDesc.of(ClassDesc.of(cls))));
                    }
                    bc.return_(bc.invokeStatic(mListCopy, List.of(list)));
                });
            });

            cc.method("directListReaders", mc -> {
                mc.returning(Map.class);
                mc.body(bc -> {
                    LocalVar map = bc.localVar("map", bc.new_(ConstructorDesc.of(LinkedHashMap.class)));
                    for (Map.Entry<Class<?>, String> e : listReaderClasses.entrySet()) {
                        bc.invokeVirtual(mMapPut, map, Const.of(e.getKey()),
                                bc.new_(ConstructorDesc.of(ClassDesc.of(e.getValue()))));
                    }
                    bc.return_(bc.invokeStatic(mMapCopy, List.of(map)));
                });
            });

            cc.method("directArrayReaders", mc -> {
                mc.returning(Map.class);
                mc.body(bc -> {
                    LocalVar map = bc.localVar("map", bc.new_(ConstructorDesc.of(LinkedHashMap.class)));
                    for (Map.Entry<Class<?>, String> e : arrayReaderClasses.entrySet()) {
                        bc.invokeVirtual(mMapPut, map, Const.of(e.getKey()),
                                bc.new_(ConstructorDesc.of(ClassDesc.of(e.getValue()))));
                    }
                    bc.return_(bc.invokeStatic(mMapCopy, List.of(map)));
                });
            });
        });
    }

    private static String jsonKey(String key) {
        StringBuilder sb = new StringBuilder(key.length() + 3);
        JqValues.appendJsonString(sb, key);
        sb.append(':');
        return sb.toString();
    }

    private static String jsonKeyPrefixed(String key, char prefix) {
        StringBuilder sb = new StringBuilder(key.length() + 4);
        sb.append(prefix);
        JqValues.appendJsonString(sb, key);
        sb.append(':');
        return sb.toString();
    }

    private static byte[] jsonKeyBytes(String key) {
        ByteOutput out = new ByteOutput(key.length() * 3 + 3);
        JqValues.appendJsonString(out, key);
        out.writeByte(':');
        return out.toByteArray();
    }

    private static byte[] jsonKeyPrefixedBytes(String key, char prefix) {
        ByteOutput out = new ByteOutput(key.length() * 3 + 4);
        out.writeByte(prefix);
        JqValues.appendJsonString(out, key);
        out.writeByte(':');
        return out.toByteArray();
    }

    private static int packIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long packLongBE(byte[] b, int off) {
        return ((long) packIntBE(b, off) << 32) | (packIntBE(b, off + 4) & 0xFFFFFFFFL);
    }
}
