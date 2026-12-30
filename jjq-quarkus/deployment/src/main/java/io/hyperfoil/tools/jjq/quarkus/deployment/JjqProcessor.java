package io.hyperfoil.tools.jjq.quarkus.deployment;

import java.lang.Enum.EnumDesc;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.jboss.jandex.AnnotationInstance;
import org.jboss.jandex.AnnotationTarget;
import org.jboss.jandex.AnnotationValue;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.DotName;
import org.jboss.jandex.IndexView;
import org.jboss.jandex.FieldInfo;
import org.jboss.jandex.MethodInfo;
import org.jboss.jandex.RecordComponentInfo;
import org.jboss.jandex.Type;
import org.jboss.logging.Logger;

import io.hyperfoil.tools.jjq.jakarta.JqBadRequestException;
import io.hyperfoil.tools.jjq.jakarta.JqBadRequestExceptionMapper;
import io.hyperfoil.tools.jjq.jakarta.JqValueParamConverterProvider;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqServerMessageBodyReader;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqServerMessageBodyWriter;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueServerMessageBodyReader;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueServerMessageBodyWriter;
import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.EnumBinding;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.KeyPolyConfig;
import io.hyperfoil.tools.jjq.mapper.KeyPolyMapping;
import io.hyperfoil.tools.jjq.mapper.PolyConfig;
import io.hyperfoil.tools.jjq.mapper.PolyMapping;
import io.hyperfoil.tools.jjq.jakarta.JqProblemPolicy;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqFormatMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqHibernateRecorder;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqMapperCustomizers;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqBuildTimeConfig;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqConfigRecorder;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqClientMapperRegistry;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqCustomizationRegistry;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqEndpointKeys;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqRestReplacementMode;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqSecureSerializationMode;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqViewMode;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.deployment.AdditionalBeanBuildItem;
import io.quarkus.arc.deployment.GeneratedBeanBuildItem;
import io.quarkus.arc.deployment.GeneratedBeanGizmo2Adaptor;
import io.quarkus.arc.deployment.SyntheticBeanBuildItem;
import io.quarkus.arc.deployment.ValidationPhaseBuildItem;
import io.quarkus.deployment.Capabilities;
import io.quarkus.deployment.Capability;
import io.quarkus.deployment.IsLocalDevelopment;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.ExecutionTime;
import io.quarkus.deployment.annotations.Produce;
import io.quarkus.deployment.annotations.Record;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.MainClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveMethodBuildItem;
import io.quarkus.deployment.builditem.nativeimage.RuntimeInitializedClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;
import io.quarkus.deployment.pkg.builditem.CurateOutcomeBuildItem;
import io.quarkus.devui.spi.page.CardPageBuildItem;
import io.quarkus.devui.spi.page.CardText;
import io.quarkus.devui.spi.page.Page;
import io.quarkus.maven.dependency.ResolvedDependency;
import io.quarkus.gizmo2.ClassOutput;
import io.quarkus.gizmo2.Const;
import io.quarkus.gizmo2.Expr;
import io.quarkus.gizmo2.GenericType;
import io.quarkus.gizmo2.Gizmo;
import io.quarkus.gizmo2.LocalVar;
import io.quarkus.gizmo2.TypeArgument;
import io.quarkus.gizmo2.creator.BlockCreator;
import io.quarkus.gizmo2.desc.ConstructorDesc;
import io.quarkus.gizmo2.desc.FieldDesc;
import io.quarkus.gizmo2.desc.MethodDesc;
import io.quarkus.resteasy.reactive.common.deployment.ServerDefaultProducesHandlerBuildItem;
import io.quarkus.smallrye.openapi.deployment.spi.AddToOpenAPIDefinitionBuildItem;
import io.quarkus.resteasy.reactive.spi.MessageBodyReaderBuildItem;
import io.quarkus.resteasy.reactive.spi.MessageBodyWriterBuildItem;
import io.quarkus.resteasy.reactive.spi.ExceptionMapperBuildItem;
import io.quarkus.resteasy.reactive.spi.ParamConverterBuildItem;
import io.quarkus.runtime.configuration.ConfigurationException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.RuntimeType;

/**
 * {@code jjq-quarkus} deployment processor (issue #65).
 *
 * <p>Discovers {@code @JqMapped} types via Jandex and pre-registers their
 * generated mappings on a CDI-managed {@link JqMapper} singleton, which the
 * {@code jjq-jakarta} JAX-RS providers pick up through {@code @Inject}.
 * Quarkus REST ({@code quarkus-rest}) discovers the providers as beans
 * through its standard {@code @Provider} scanning; the extension pins them
 * unremovable and adds explicit serialiser entries (application scanning
 * only covers app classes, not providers from dependency jars). The
 * Hibernate {@code FormatMapper} is wired for Jackson-free applications
 * (the build fails fast when the Jackson extension is present).</p>
 */
public class JjqProcessor {

    private static final Logger LOG = Logger.getLogger(JjqProcessor.class);

    /** Generated CDI producer for the application mapper (one per application). */
    static final String PRODUCER_CLASS = "io.hyperfoil.tools.jjq.quarkus.generated.JjqMapperProducer";

    /** Shared stackless fallback signal thrown by generated readers. */
    private static final FieldDesc FALLBACK_INSTANCE =
            FieldDesc.of(DirectReadFallbackException.class, "INSTANCE");

    /** Cursor reads for double/float fields (#206): set doubleHolder, cast on read. */
    private static final MethodDesc M_READ_DOUBLE = MethodDesc.of(
            JqValues.JqCursor.class, "readDouble", boolean.class);
    private static final MethodDesc M_DOUBLE_VALUE = MethodDesc.of(
            JqValues.JqCursor.class, "doubleValue", double.class);
    private static final MethodDesc M_FLOAT_VALUE = MethodDesc.of(
            JqValues.JqCursor.class, "floatValue", float.class);

    /** Cursor read for plain-enum fields (#206): Enum.valueOf on the wire name. */
    private static final MethodDesc M_READ_ENUM = MethodDesc.of(
            JqValues.JqCursor.class, "readEnum", java.lang.Enum.class, Class.class);
    /** Cursor classification of an enum value token against baked spellings (#277). */
    private static final MethodDesc M_INDEX_ENUM_VALUE = MethodDesc.of(
            JqValues.JqCursor.class, "indexEnumValue", int.class, byte[][].class, int[].class);
    /** Bridges for nested fields, collection elements and map values (#206/#7/#262):
     *  convert non-user failures into whole-document fallback while propagating
     *  user constructor/setter failures with their enclosing path segments. */
    private static final MethodDesc M_READ_ELEMENT_FIELD = MethodDesc.of(
            DirectReader.class, "readElementAt", Object.class,
            DirectReader.class, JqValues.JqCursor.class, JqMapper.class, String.class);
    private static final MethodDesc M_READ_ELEMENT_INDEX = MethodDesc.of(
            DirectReader.class, "readElementAt", Object.class,
            DirectReader.class, JqValues.JqCursor.class, JqMapper.class, String.class, int.class);
    private static final MethodDesc M_READ_ELEMENT_KEY = MethodDesc.of(
            DirectReader.class, "readElementAt", Object.class,
            DirectReader.class, JqValues.JqCursor.class, JqMapper.class, String.class, String.class);
    private static final MethodDesc M_DR_USER_FAILURE = MethodDesc.of(
            DirectReader.class, "userFailure", DirectReadFallbackException.class,
            JqMapperException.class);
    /** Cursor array iteration for collection fields and top-level readers (#7). */
    private static final MethodDesc M_BEGIN_ARRAY = MethodDesc.of(
            JqValues.JqCursor.class, "beginArray", boolean.class);
    private static final MethodDesc M_NEXT_ELEMENT = MethodDesc.of(
            JqValues.JqCursor.class, "nextElement", boolean.class);
    /** Collection element insert. Gizmo emits invokevirtual, so the owners
     *  are DECLARING classes: ArrayList for lists, HashSet for sets
     *  (LinkedHashSet inherits its declaration; receivers subtype both). */
    private static final MethodDesc M_LIST_ADD = MethodDesc.of(
            java.util.ArrayList.class, "add", boolean.class, Object.class);
    private static final MethodDesc M_SET_ADD = MethodDesc.of(
            java.util.HashSet.class, "add", boolean.class, Object.class);
    /** Typed array materialization on a cached zero-length template (#7). */
    private static final MethodDesc M_LIST_TO_ARRAY = MethodDesc.of(
            java.util.ArrayList.class, "toArray", Object[].class, Object[].class);
    private static final MethodDesc M_ARRAY_NEW_INSTANCE = MethodDesc.of(
            java.lang.reflect.Array.class, "newInstance",
            Object.class, Class.class, int.class);
    /** Optional wrapping for Optional-typed fields (#7). */
    private static final MethodDesc M_OPTIONAL_EMPTY = MethodDesc.of(
            java.util.Optional.class, "empty", java.util.Optional.class);
    private static final MethodDesc M_OPTIONAL_OF = MethodDesc.of(
            java.util.Optional.class, "of", java.util.Optional.class, Object.class);
    /** Object iteration & map writes for Map<String, V> fields (#227). */
    private static final MethodDesc M_BEGIN_OBJECT = MethodDesc.of(
            JqValues.JqCursor.class, "beginObject", boolean.class);
    private static final MethodDesc M_NEXT_FIELD = MethodDesc.of(
            JqValues.JqCursor.class, "nextField", boolean.class);
    private static final MethodDesc M_READ_OBJECT_KEY = MethodDesc.of(
            JqValues.JqCursor.class, "readObjectKey", String.class);
    private static final MethodDesc M_EXPECT_COLON = MethodDesc.of(
            JqValues.JqCursor.class, "expectColon", boolean.class);
    private static final MethodDesc M_MAP_CONTAINS_KEY = MethodDesc.of(
            java.util.HashMap.class, "containsKey", boolean.class, Object.class);
    private static final MethodDesc M_MAP_PUT = MethodDesc.of(
            java.util.HashMap.class, "put", Object.class, Object.class, Object.class);
    /** Shared DirectReader scalar & primitive-array helpers (#227). */
    private static final MethodDesc M_DR_SHORT = MethodDesc.of(DirectReader.class, "readShort", short.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_BYTE = MethodDesc.of(DirectReader.class, "readByte", byte.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_CHAR = MethodDesc.of(DirectReader.class, "readChar", char.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_BIG_DECIMAL = MethodDesc.of(DirectReader.class, "readBigDecimal", java.math.BigDecimal.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_BIG_INTEGER = MethodDesc.of(DirectReader.class, "readBigInteger", java.math.BigInteger.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_UUID = MethodDesc.of(DirectReader.class, "readUuid", java.util.UUID.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_INSTANT = MethodDesc.of(DirectReader.class, "readInstant", java.time.Instant.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_LOCAL_DATE = MethodDesc.of(DirectReader.class, "readLocalDate", java.time.LocalDate.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_LOCAL_TIME = MethodDesc.of(DirectReader.class, "readLocalTime", java.time.LocalTime.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_LOCAL_DATE_TIME = MethodDesc.of(DirectReader.class, "readLocalDateTime", java.time.LocalDateTime.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_OFFSET_DATE_TIME = MethodDesc.of(DirectReader.class, "readOffsetDateTime", java.time.OffsetDateTime.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_ZONED_DATE_TIME = MethodDesc.of(DirectReader.class, "readZonedDateTime", java.time.ZonedDateTime.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_DURATION = MethodDesc.of(DirectReader.class, "readDuration", java.time.Duration.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_BYTE_ARRAY_B64 = MethodDesc.of(DirectReader.class, "readByteArray", byte[].class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_BYTE_BUFFER = MethodDesc.of(DirectReader.class, "readByteBuffer", java.nio.ByteBuffer.class, JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class);
    private static final MethodDesc M_DR_INT_ARRAY = MethodDesc.of(DirectReader.class, "readIntArray", int[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_LONG_ARRAY = MethodDesc.of(DirectReader.class, "readLongArray", long[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_DOUBLE_ARRAY = MethodDesc.of(DirectReader.class, "readDoubleArray", double[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_FLOAT_ARRAY = MethodDesc.of(DirectReader.class, "readFloatArray", float[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_BOOLEAN_ARRAY = MethodDesc.of(DirectReader.class, "readBooleanArray", boolean[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_SHORT_ARRAY = MethodDesc.of(DirectReader.class, "readShortArray", short[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_BYTE_ARRAY = MethodDesc.of(DirectReader.class, "readByteArray", byte[].class, JqValues.JqCursor.class);
    private static final MethodDesc M_DR_CHAR_ARRAY = MethodDesc.of(DirectReader.class, "readCharArray", char[].class, JqValues.JqCursor.class);
    /** Shared DirectReader constructor/setter error wrappers (#260). */
    private static final MethodDesc M_DR_CONSTRUCT_FAILED = MethodDesc.of(
            DirectReader.class, "constructFailed", JqMapperException.class, Class.class, Throwable.class);
    private static final MethodDesc M_DR_WRITE_FAILED = MethodDesc.of(
            DirectReader.class, "writeFailed", JqMapperException.class, String.class, Class.class, Throwable.class);

    private static final DotName JQ_MAPPED = DotName.createSimple(JqMapped.class.getName());
    private static final DotName JQ_TYPE = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqType");
    private static final DotName JQ_NAME = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqName");
    private static final DotName JQ_KEYS = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqKeys");
    private static final DotName JQ_ENUM = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqEnum");
    private static final DotName JQ_BUILDER = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqBuilder");
    private static final DotName JQ_CONVERTER = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqConverter");
    private static final DotName JQ_ADAPTER = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqAdapter");
    private static final DotName JQ_ID = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqId");
    private static final DotName JQ_ROOT_NAME = DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqRootName");
    private static final DotName JQ_MAPPER = DotName.createSimple(JqMapper.class.getName());
    private static final DotName JSON_IDENTITY_INFO =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonIdentityInfo");
    private static final DotName JSON_ROOT_NAME =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonRootName");
    private static final DotName JSON_SERIALIZE =
            DotName.createSimple("com.fasterxml.jackson.databind.annotation.JsonSerialize");
    private static final DotName TOOLS_JSON_SERIALIZE =
            DotName.createSimple("tools.jackson.databind.annotation.JsonSerialize");
    private static final DotName JSON_DESERIALIZE =
            DotName.createSimple("com.fasterxml.jackson.databind.annotation.JsonDeserialize");
    private static final DotName TOOLS_JSON_DESERIALIZE =
            DotName.createSimple("tools.jackson.databind.annotation.JsonDeserialize");
    private static final DotName JDBC_TYPE_CODE =
            DotName.createSimple("org.hibernate.annotations.JdbcTypeCode");
    private static final DotName OPENAPI_SCHEMA =
            DotName.createSimple("org.eclipse.microprofile.openapi.annotations.media.Schema");
    private static final DotName JQ_REQUIRED =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqRequired");
    private static final DotName JQ_IGNORE =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqIgnore");
    private static final DotName JQ_NAMING =
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqNaming");
    private static final DotName VOID = DotName.createSimple("java.lang.Void");
    private static final int SQL_JSON = 3001;
    private static final int SQL_JSON_ARRAY = 3018;
    private static final int SQL_XML = 2009;
    private static final int SQL_XML_ARRAY = 3019;
    private static final DotName JSON_TYPE_INFO =
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonTypeInfo");
    private static final DotName JSONB_TYPE_INFO =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbTypeInfo");
    private static final DotName JSONB_TYPE_ADAPTER =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbTypeAdapter");
    private static final DotName JSONB_VISIBILITY =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbVisibility");
    private static final DotName JSONB_TYPE_SERIALIZER =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbTypeSerializer");
    private static final DotName JSONB_TYPE_DESERIALIZER =
            DotName.createSimple("jakarta.json.bind.annotation.JsonbTypeDeserializer");
    private static final DotName JSONB_ADAPTER =
            DotName.createSimple("jakarta.json.bind.adapter.JsonbAdapter");
    private static final DotName JSONB_SERIALIZER =
            DotName.createSimple("jakarta.json.bind.serializer.JsonbSerializer");
    private static final DotName JSONB_DESERIALIZER =
            DotName.createSimple("jakarta.json.bind.serializer.JsonbDeserializer");
    /**
     * Class-level annotations that {@code JqMapper}, {@code PolyMapping},
     * {@code IdInfo}, or built-in annotation bridges still inspect via
     * {@link Class#getAnnotation} at runtime (or that disable generated
     * view support, as with {@code @JqId}). Verified {@code @JqMapped}
     * records carrying any of these keep full reflection registration.
     */
    private static final Set<DotName> RUNTIME_CLASS_ANNOTATIONS = Set.of(
            JQ_ID, JSON_IDENTITY_INFO,
            JQ_NAME, JQ_ROOT_NAME, JSON_ROOT_NAME,
            JQ_BUILDER, JQ_CONVERTER,
            JSON_SERIALIZE, JSON_DESERIALIZE,
            TOOLS_JSON_SERIALIZE, TOOLS_JSON_DESERIALIZE,
            JSONB_TYPE_ADAPTER, JSONB_VISIBILITY,
            JSONB_TYPE_SERIALIZER, JSONB_TYPE_DESERIALIZER);
    private static final DotName JAKARTA_INJECT =
            DotName.createSimple("jakarta.inject.Inject");
    private static final DotName SINGLETON = DotName.createSimple(Singleton.class.getName());

    private static final String JSON = "application/json";
    private static final String TEXT_JSON = "text/json";
    private static final String NDJSON = "application/x-ndjson";
    private static final String STREAM_JSON = "application/stream+json";
    private static final List<String> JSON_MEDIA_TYPES =
            List.of(JSON, TEXT_JSON, NDJSON, STREAM_JSON);

    /** Wire type for RFC 9457 problem details (no JAX-RS constant exists). */
    private static final String PROBLEM_JSON = "application/problem+json";

    /**
     * Never loaded as a class (the application may not have http-problem):
     * registration below passes this name as a string only.
     */
    private static final String HTTP_PROBLEM_CLASS = "io.quarkiverse.httpproblem.HttpProblem";

    /** REST JSON engines whose presence keeps HttpProblem on the engine path. */
    private static final java.util.Set<String> JSON_ENGINE_ARTIFACTS = java.util.Set.of(
            "quarkus-rest-jackson", "quarkus-resteasy-jackson",
            "quarkus-rest-jsonb", "quarkus-resteasy-jsonb");

    /** REST Client JSON engines whose presence keeps non-@JqMapped models on the JSON-B/Jackson client path. */
    private static final java.util.Set<String> CLIENT_JSON_ENGINE_ARTIFACTS = java.util.Set.of(
            "quarkus-rest-client-jackson", "quarkus-resteasy-client-jackson",
            "quarkus-rest-client-jsonb", "quarkus-resteasy-client-jsonb");

    private static final String[] BODY_PROVIDER_CLASSES = {
            // Portable jjq-jakarta MessageBodyReader/Writer classes are
            // deliberately NOT CDI beans in Quarkus: their @Provider
            // annotations would make Quarkus bean scanning register them as
            // competing serialisers alongside the Quarkus server SPI versions.
            JjqServerMessageBodyReader.class.getName(),
            JjqServerMessageBodyWriter.class.getName(),
            JjqValueServerMessageBodyReader.class.getName(),
            JjqValueServerMessageBodyWriter.class.getName(),
            JqValueParamConverterProvider.class.getName(),
            JqBadRequestExceptionMapper.class.getName(),
    };

    // Client providers are named as strings: referencing their classes here
    // would load them (and the REST client SPI) in server-only applications,
    // where resteasy-reactive-client is absent (issue #296).
    private static final String CLIENT_MAPPED_READER =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqClientMessageBodyReader";
    private static final String CLIENT_MAPPED_WRITER =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqClientMessageBodyWriter";
    private static final String CLIENT_VALUE_READER =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueClientMessageBodyReader";
    private static final String CLIENT_VALUE_WRITER =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueClientMessageBodyWriter";

    private static final String[] CLIENT_BODY_PROVIDER_CLASSES = {
            CLIENT_MAPPED_READER,
            CLIENT_MAPPED_WRITER,
            CLIENT_VALUE_READER,
            CLIENT_VALUE_WRITER,
    };

    /**
     * Annotation bridges auto-registered when their modules are application
     * dependencies. Order is load-bearing: bridges are consulted in
     * registration order after native annotations, matching the annotation
     * processor's precedence (Jackson before JSON-B).
     */
    private record BridgeModule(String group, String artifact, String bridgeClass) {}

    private static final List<BridgeModule> BRIDGE_MODULES = List.of(
            new BridgeModule("io.hyperfoil.tools", "jjq-mapper-jackson",
                    "io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge"),
            new BridgeModule("io.hyperfoil.tools", "jjq-mapper-jsonb",
                    "io.hyperfoil.tools.jjq.mapper.jsonb.JsonbAnnotationBridge"));

    /** Runtime bridge that reads the extension's own {@code @SecureField} (#296). */
    private static final String SECURE_FIELD_BRIDGE =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqSecureFieldBridge";

    /** Qute value resolver registered only when the application has Qute (#300). */
    private static final String QUTE_RESOLVER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JqValueQuteResolver";

    private static final DotName CLIENT_OBJECT_MAPPER = DotName.createSimple(
            "io.hyperfoil.tools.jjq.quarkus.ClientObjectMapper");
    private static final DotName CUSTOM_SERIALIZATION = DotName.createSimple(
            "io.hyperfoil.tools.jjq.quarkus.CustomSerialization");
    private static final DotName CUSTOM_DESERIALIZATION = DotName.createSimple(
            "io.hyperfoil.tools.jjq.quarkus.CustomDeserialization");
    private static final DotName SECURE_FIELD = DotName.createSimple(
            "io.hyperfoil.tools.jjq.quarkus.SecureField");
    private static final DotName JQ_VIEW = DotName.createSimple(
            "io.hyperfoil.tools.jjq.mapper.JqView");
    private static final DotName JSON_VIEW = DotName.createSimple(
            "com.fasterxml.jackson.annotation.JsonView");
    private static final DotName JQ_MAPPER_CUSTOMIZER = DotName.createSimple(
            JqMapperCustomizer.class.getName());

    private static final String CLIENT_MAPPER_REGISTRY_NAME = "JjqClientMapperRegistryImpl";
    private static final String CUSTOMIZATION_REGISTRY_NAME = "JjqCustomizationRegistryImpl";

    /** Jandex name of the bridge SPI, for custom-bridge detection (issue #295). */
    private static final DotName ANNOTATION_BRIDGE =
            DotName.createSimple(AnnotationBridge.class.getName());

    /** Bean-defining annotations that make an indexed bridge an active bean. */
    private static final Set<DotName> BEAN_SCOPES = Set.of(
            DotName.createSimple("jakarta.inject.Singleton"),
            DotName.createSimple("jakarta.enterprise.context.ApplicationScoped"),
            DotName.createSimple("jakarta.enterprise.context.Dependent"),
            DotName.createSimple("jakarta.enterprise.context.RequestScoped"),
            DotName.createSimple("jakarta.enterprise.context.SessionScoped"),
            DotName.createSimple("jakarta.enterprise.context.ConversationScoped"));
    private static final DotName STEREOTYPE =
            DotName.createSimple("jakarta.enterprise.inject.Stereotype");
    private static final DotName PRODUCES =
            DotName.createSimple("jakarta.enterprise.inject.Produces");

    /**
     * Whether the http-problem extension renders the application's errors:
     * when {@code quarkus-http-problem} is an application dependency, bind
     * failures render problem details unconditionally for consistency with
     * every other 4xx (issue #153). Pure presence check on the application
     * model, without loading http-problem classes at runtime.
     */
    static boolean httpProblemPresent(Collection<ResolvedDependency> dependencies) {
        return dependencies.stream().anyMatch(d -> d.getGroupId().equals("io.quarkiverse.httpproblem")
                && d.getArtifactId().equals("quarkus-http-problem"));
    }

    /**
     * Whether a JSON engine that renders {@code HttpProblem} is present.
     * Jackson variants cannot reach here (rejected above), so in practice
     * this is the JSON-B REST extensions; all four are listed so the gate
     * stays correct if the rejection ever narrows. Pure presence check on
     * the application model, without loading engine classes.
     */
    static boolean jsonEnginePresent(Collection<ResolvedDependency> dependencies) {
        return dependencies.stream().anyMatch(d -> d.getGroupId().equals("io.quarkus")
                && JSON_ENGINE_ARTIFACTS.contains(d.getArtifactId()));
    }

    static boolean anyJsonRestEnginePresent(Collection<ResolvedDependency> dependencies) {
        return dependencies.stream().anyMatch(d -> d.getGroupId().equals("io.quarkus")
                && (JSON_ENGINE_ARTIFACTS.contains(d.getArtifactId())
                        || CLIENT_JSON_ENGINE_ARTIFACTS.contains(d.getArtifactId())));
    }

    /**
     * Whether the engine-free problem writer applies: http-problem present
     * and no JSON engine able to serve it instead (issue #176).
     */
    static boolean problemWriterWanted(Collection<ResolvedDependency> dependencies) {
        return httpProblemPresent(dependencies) && !jsonEnginePresent(dependencies);
    }

    /**
     * Bridge classes for explicitly included bridge modules, in precedence
     * order. Presence in the application model is the opt-in (never
     * transitive-only guessing, never ServiceLoader at runtime).
     */
    static List<String> bridgeClassNames(Collection<ResolvedDependency> dependencies) {
        List<String> names = new ArrayList<>();
        for (BridgeModule bridge : BRIDGE_MODULES) {
            if (dependencies.stream().anyMatch(d -> d.getGroupId().equals(bridge.group())
                    && d.getArtifactId().equals(bridge.artifact()))) {
                names.add(bridge.bridgeClass());
            }
        }
        return names;
    }

    /** Built-in bridge class names, which never count as custom (issue #295). */
    static Set<String> builtInBridgeClassNames() {
        Set<String> names = new LinkedHashSet<>();
        for (BridgeModule bridge : BRIDGE_MODULES) {
            names.add(bridge.bridgeClass());
        }
        names.add(SECURE_FIELD_BRIDGE);
        return names;
    }

    /**
     * User bridges discovered through {@link java.util.ServiceLoader} on the
     * application classpath, excluding classes already registered from
     * explicit bridge modules (issue #295). The provider type is inspected
     * without instantiating the bridge.
     *
     * @param cl       the classloader carrying application services
     * @param excluded class names to skip
     * @return discovered bridge class names in service-file order
     */
    static List<String> discoverServiceLoaderBridges(ClassLoader cl, Collection<String> excluded) {
        Set<String> seen = new LinkedHashSet<>(excluded);
        List<String> names = new ArrayList<>();
        try {
            for (java.util.ServiceLoader.Provider<AnnotationBridge> provider
                    : java.util.ServiceLoader.load(AnnotationBridge.class, cl).stream().toList()) {
                String name = provider.type().getName();
                if (seen.add(name)) {
                    names.add(name);
                }
            }
        } catch (java.util.ServiceConfigurationError e) {
            throw new IllegalStateException("jjq: broken AnnotationBridge service registration: "
                    + e.getMessage(), e);
        }
        return names;
    }

    /**
     * Bridges active for augmentation and runtime registration: explicit
     * bridge modules first (load-bearing precedence), then user
     * ServiceLoader bridges (issue #295).
     *
     * @param dependencies the application model dependencies
     * @param cl           the deployment classloader
     * @return bridge class names in registration order
     */
    static List<String> activeBridgeClassNames(Collection<ResolvedDependency> dependencies,
            ClassLoader cl) {
        List<String> names = new ArrayList<>(bridgeClassNames(dependencies));
        // The extension's own security bridge is always available at runtime;
        // it only contributes @SecureField role metadata (#296).
        names.add(SECURE_FIELD_BRIDGE);
        // Built-in modules are registered only when they are application
        // dependencies: a ServiceLoader hit on the (deployment) classpath
        // does not imply the class is present at runtime.
        List<String> discovered = discoverServiceLoaderBridges(cl, builtInBridgeClassNames());
        for (String name : discovered) {
            // The producer emits direct `new` calls for these, so a provider
            // method or non-public constructor would fail at runtime instead
            // of at build time (issue #295 review).
            validateServiceBridge(name, cl);
        }
        names.addAll(discovered);
        return names;
    }

    /**
     * Validate that a ServiceLoader bridge can be constructed with the
     * direct {@code new} call the generated producer emits.
     *
     * @param className the bridge class name
     * @param cl        the deployment classloader
     * @throws IllegalStateException when the bridge is missing, wrong-typed,
     *                               or has no public no-arg constructor
     */
    static void validateServiceBridge(String className, ClassLoader cl) {
        Class<?> cls;
        try {
            cls = Class.forName(className, false, cl);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalStateException("jjq: cannot load ServiceLoader bridge "
                    + className, e);
        }
        if (!AnnotationBridge.class.isAssignableFrom(cls)) {
            throw new IllegalStateException("jjq: ServiceLoader bridge " + className
                    + " does not implement AnnotationBridge");
        }
        int modifiers = cls.getModifiers();
        if (!Modifier.isPublic(modifiers) || Modifier.isAbstract(modifiers)
                || cls.isInterface()) {
            throw new IllegalStateException("jjq: ServiceLoader bridge " + className
                    + " must be a public concrete class; the generated producer constructs"
                    + " it directly.");
        }
        try {
            cls.getConstructor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("jjq: ServiceLoader bridge " + className
                    + " has no public no-arg constructor; the generated producer constructs"
                    + " service bridges directly. Add a public no-arg constructor, or register"
                    + " the bridge as a CDI bean instead.", e);
        }
    }

    /**
     * Whether the application contributes a bridge that the static codegen
     * cannot see: a CDI bean implementing {@link AnnotationBridge}, or a
     * ServiceLoader registration outside the built-in modules. Generated
     * mappings, enum bindings, polymorphic tables and direct readers bake
     * annotation semantics at build time, so they are all skipped for such
     * applications and the reflective path (which sees every bridge)
     * serves the types instead (issue #295).
     *
     * @param index the combined index
     * @param cl    the deployment classloader
     * @return true when a custom bridge is present
     */
    static boolean customBridgePresent(IndexView index, ClassLoader cl) {
        Set<String> builtIns = builtInBridgeClassNames();
        for (org.jboss.jandex.ClassInfo info : index.getAllKnownImplementors(ANNOTATION_BRIDGE)) {
            if (Modifier.isAbstract(info.flags()) || info.isInterface()) {
                continue;
            }
            if (builtIns.contains(info.name().toString())) {
                continue;
            }
            // A helper or profile-excluded implementor is not necessarily an
            // active bridge; only CDI bean classes change runtime semantics.
            if (isCdiBeanCandidate(info, index)) {
                return true;
            }
        }
        for (AnnotationInstance produces : index.getAnnotations(PRODUCES)) {
            if (produces.target().kind() != AnnotationTarget.Kind.METHOD) {
                continue;
            }
            Type returnType = produces.target().asMethod().returnType();
            if (returnType.name().equals(ANNOTATION_BRIDGE)
                    || implementsBridge(returnType.name(), index)) {
                return true;
            }
        }
        return !discoverServiceLoaderBridges(cl, builtIns).isEmpty();
    }

    /** Whether a class carries a bean-defining scope or stereotype annotation. */
    private static boolean isCdiBeanCandidate(org.jboss.jandex.ClassInfo info, IndexView index) {
        for (DotName scope : BEAN_SCOPES) {
            if (info.hasDeclaredAnnotation(scope)) {
                return true;
            }
        }
        for (AnnotationInstance annotation : info.annotations()) {
            if (annotation.target().kind() != AnnotationTarget.Kind.CLASS) {
                continue;
            }
            org.jboss.jandex.ClassInfo meta = index.getClassByName(annotation.name());
            if (meta != null && meta.hasDeclaredAnnotation(STEREOTYPE)) {
                return true;
            }
        }
        return false;
    }

    /** Walk the indexed hierarchy of {@code start} looking for the bridge SPI. */
    private static boolean implementsBridge(DotName start, IndexView index) {
        java.util.ArrayDeque<DotName> todo = new java.util.ArrayDeque<>();
        Set<DotName> seen = new LinkedHashSet<>();
        todo.add(start);
        while (!todo.isEmpty()) {
            DotName name = todo.removeFirst();
            if (!seen.add(name)) {
                continue;
            }
            if (name.equals(ANNOTATION_BRIDGE)) {
                return true;
            }
            org.jboss.jandex.ClassInfo info = index.getClassByName(name);
            if (info == null) {
                continue;
            }
            todo.addAll(info.interfaceNames());
            if (info.superName() != null) {
                todo.add(info.superName());
            }
        }
        return false;
    }

    /**
     * Binding class name for an enum, colocated in the enum's package like
     * {@code _JqMapping} classes (same package keeps future member access
     * options open; nested {@code $} becomes {@code _}).
     */
    static String enumBindingClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_EnumBinding";
    }

    @BuildStep
    FeatureBuildItem feature() {
        return new FeatureBuildItem("jjq");
    }

    @BuildStep
    RuntimeInitializedClassBuildItem runtimeInitializedDupHashSeed() {
        return new RuntimeInitializedClassBuildItem(
                "io.hyperfoil.tools.jjq.value.JqValues$DupHashSeed");
    }

    /**
     * Endpoints without an explicit {@code @Produces} default to
     * {@code application/json}, matching {@code quarkus-rest-jackson}
     * (issue #296).
     *
     * @return the JSON default-produces handler
     */
    @BuildStep
    ServerDefaultProducesHandlerBuildItem jsonDefaultProduces() {
        return ServerDefaultProducesHandlerBuildItem.json();
    }

    /**
     * Fail the build when the Jackson extension shares the classpath: both
     * extensions register JSON serializers for the same types, and silent
     * provider-selection order would make behavior nondeterministic.
     * Plain Jackson library jars carry no capability and are unaffected.
     */
    @BuildStep
    void rejectJacksonExtension(Capabilities capabilities, ValidationPhaseBuildItem validationPhase,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<ValidationPhaseBuildItem.ValidationErrorBuildItem> validationErrors) {
        // quarkus-rest-jackson and quarkus-resteasy-jackson both depend on
        // quarkus-jackson, so the single JACKSON capability covers every variant.
        if (capabilities.isPresent(Capability.JACKSON)) {
            validationErrors.produce(new ValidationPhaseBuildItem.ValidationErrorBuildItem(new ConfigurationException(
                    "jjq-quarkus and quarkus-jackson were both detected on the classpath,"
                            + " but they cannot be used together.\n"
                            + "These two JSON mapping extensions are mutually exclusive: please use only one of them.\n"
                            + jacksonCarrierReport(curateOutcome)
                            + "Either remove quarkus-jackson (including quarkus-rest-jackson or quarkus-resteasy-jackson,"
                            + " which depend on it) and keep jjq-quarkus,"
                            + " or remove jjq-quarkus and keep Jackson.")));
        }
    }

    /**
     * Names the dependency chain pulling in {@code quarkus-jackson}, so a
     * transitively-arriving Jackson (Roq today, something else tomorrow)
     * does not require {@code dependency:tree} archaeology (issue #200).
     * Best effort: any model surprise yields "" and the error keeps its
     * previous text. At most three chains; the hard fail stays as strict.
     */
    static String jacksonCarrierReport(CurateOutcomeBuildItem curateOutcome) {
        try {
            var childrenByParent = new java.util.LinkedHashMap<String, List<String>>();
            for (ResolvedDependency dep : curateOutcome.getApplicationModel().getDependencies()) {
                var children = new ArrayList<String>();
                for (var coords : dep.getDependencies()) {
                    children.add(coords.getGroupId() + ":" + coords.getArtifactId());
                }
                childrenByParent.put(dep.getGroupId() + ":" + dep.getArtifactId(), children);
            }
            List<List<String>> chains =
                    carrierChains(childrenByParent, "io.quarkus:quarkus-jackson");
            if (chains.isEmpty()) return "";
            var out = new StringBuilder();
            for (List<String> chain : chains) {
                if (chain.size() == 1) {
                    out.append("quarkus-jackson is declared directly in your dependencies.\n");
                } else {
                    out.append("quarkus-jackson is present via: ")
                            .append(String.join(" <- ", shortNames(chain)))
                            .append(" <- your dependencies.\n");
                }
            }
            return out.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static List<String> shortNames(List<String> coordinates) {
        var shortNames = new ArrayList<String>(coordinates.size());
        for (String coordinate : coordinates) {
            int colon = coordinate.indexOf(':');
            shortNames.add(colon < 0 ? coordinate : coordinate.substring(colon + 1));
        }
        return shortNames;
    }

    /**
     * Shortest dependent chains from {@code target} up to model roots,
     * broadest-first, capped at three. Pure function of the graph for
     * unit testing; each chain lists target first and a root last.
     * Cycles terminate via per-path visited sets.
     *
     * @param childrenByParent parent coordinates to direct-child coordinates
     * @param target the coordinates to trace upward
     * @return up to three target-first chains (never null, possibly empty)
     */
    static List<List<String>> carrierChains(java.util.Map<String, List<String>> childrenByParent,
            String target) {
        var parents = new java.util.LinkedHashMap<String, List<String>>();
        for (var entry : childrenByParent.entrySet()) {
            for (String child : entry.getValue()) {
                parents.computeIfAbsent(child, k -> new ArrayList<>()).add(entry.getKey());
            }
        }
        if (!parents.containsKey(target) && !childrenByParent.containsKey(target)) {
            return List.of();
        }
        var chains = new ArrayList<List<String>>();
        var queue = new ArrayDeque<List<String>>();
        queue.add(new ArrayList<>(List.of(target)));
        while (!queue.isEmpty() && chains.size() < 3) {
            List<String> path = queue.removeFirst();
            String head = path.get(path.size() - 1);
            List<String> ups = parents.getOrDefault(head, List.of());
            if (ups.isEmpty()) {
                chains.add(path);
                continue;
            }
            for (String up : ups) {
                if (path.contains(up)) continue;
                var longer = new ArrayList<>(path);
                longer.add(up);
                queue.add(longer);
            }
        }
        return chains;
    }

    /**
     * Resolve the generated {@code _JqMapping} class name for a {@code @JqMapped}
     * type, mirroring {@code JqMapper.loadGenerated}'s naming convention
     * ({@code $} becomes {@code _}, suffix {@code _JqMapping}).
     *
     * @param className the Jandex dotted class name (nested classes use {@code $})
     * @return the generated mapping class name
     */
    static String mappingClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_JqMapping";
    }

    private record ClientMapperEntry(Class<?> clientClass, MethodDesc method,
            boolean takesMapper) {
    }

    private record CustomizationEntry(String packageName, String key, boolean serialize,
            Class<?> functionClass) {
    }

    /**
     * Generate the {@code @ClientObjectMapper} registry (issue #296). The
     * REST client listener stamps the actual client interface on the client
     * configuration, so a client mapper never leaks into a sibling that
     * shares a base interface. Each annotated method is invoked with direct
     * bytecode; misses are O(1).
     */
    @BuildStep
    void generateClientMapperRegistry(CombinedIndexBuildItem combinedIndex,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        IndexView index = combinedIndex.getIndex();
        Map<String, MethodInfo> mapperMethods = new LinkedHashMap<>();
        for (AnnotationInstance instance : index.getAnnotations(CLIENT_OBJECT_MAPPER)) {
            if (instance.target().kind() != AnnotationTarget.Kind.METHOD) continue;
            MethodInfo method = instance.target().asMethod();
            String owner = method.declaringClass().name().toString();
            if (owner.contains("$Companion")) continue;
            validateClientMapperMethod(method);
            if (mapperMethods.putIfAbsent(owner, method) != null) {
                throw new IllegalStateException("Only one @ClientObjectMapper method is allowed on "
                        + owner);
            }
        }

        if (mapperMethods.isEmpty()) return;

        // Seed from every annotated owner and all of its sub-interfaces:
        // this covers @RegisterRestClient clients, programmatic clients with
        // a concrete implementor, and inherited-method sub-interfaces.
        // inheritedClientMapper starts at the candidate, so a sub-interface's
        // own @ClientObjectMapper wins over a parent's.
        Set<String> candidates = new LinkedHashSet<>();
        for (String owner : mapperMethods.keySet()) {
            candidates.add(owner);
            for (ClassInfo sub : index.getAllKnownSubinterfaces(DotName.createSimple(owner))) {
                candidates.add(sub.name().toString());
            }
        }
        Map<String, MethodInfo> effective = new LinkedHashMap<>();
        for (String candidate : candidates) {
            ClassInfo clazz = index.getClassByName(DotName.createSimple(candidate));
            if (clazz == null) continue;
            MethodInfo mapper = inheritedClientMapper(clazz, mapperMethods, index);
            if (mapper != null) effective.put(candidate, mapper);
        }

        ClassOutput output = new GeneratedBeanGizmo2Adaptor(generatedBeans);
        Map<String, List<ClientMapperEntry>> byPackage = new LinkedHashMap<>();
        for (var entry : effective.entrySet()) {
            Class<?> clientClass;
            try {
                clientClass = Class.forName(entry.getKey(), false, loader);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("Cannot load REST client interface " + entry.getKey(), e);
            }
            requireAccessible(clientClass, clientClass.getPackageName(), "REST client interface");
            MethodInfo mapper = entry.getValue();
            Class<?> owner;
            try {
                owner = Class.forName(mapper.declaringClass().name().toString(), false, loader);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("Cannot load client mapper owner "
                        + mapper.declaringClass().name(), e);
            }
            requireAccessible(owner, clientClass.getPackageName(), "client mapper method owner");
            List<Class<?>> params = mapper.parametersCount() == 0
                    ? List.of() : List.of(JqMapper.class);
            MethodDesc desc = MethodDesc.of(owner, mapper.name(), JqMapper.class, params);
            byPackage.computeIfAbsent(clientClass.getPackageName(), key -> new ArrayList<>())
                    .add(new ClientMapperEntry(clientClass, desc, !params.isEmpty()));
        }

        for (var group : byPackage.entrySet()) {
            List<ClientMapperEntry> entries = group.getValue();
            Gizmo.create(output).withDebugInfo(false).withParameters(false)
                    .class_(className(group.getKey(), CLIENT_MAPPER_REGISTRY_NAME), cc -> {
                        cc.implements_(JjqClientMapperRegistry.class);
                        cc.addAnnotation(Singleton.class);
                        cc.defaultConstructor();
                        cc.method("mapper", mc -> {
                            mc.returning(JqMapper.class);
                            var clientClass = mc.parameter("clientClass", Class.class);
                            var defaultMapper = mc.parameter("defaultMapper", JqMapper.class);
                            mc.body(bc -> {
                                for (ClientMapperEntry entry : entries) {
                                    bc.if_(bc.eq(clientClass, Const.of(entry.clientClass())),
                                            then -> {
                                                LocalVar result = then.localVar("mapper",
                                                        then.invokeStatic(entry.method(),
                                                                entry.takesMapper()
                                                                        ? List.of(defaultMapper)
                                                                        : List.of()));
                                                then.if_(then.isNull(result), missing -> missing.throw_(
                                                        JqMapperException.class,
                                                        Const.of("@ClientObjectMapper on "
                                                                + entry.clientClass().getName()
                                                                + " returned null")));
                                                then.return_(result);
                                            });
                                }
                                bc.return_(Const.ofNull(JqMapper.class));
                            });
                        });
                        cc.method("isEmpty", mc -> {
                            mc.returning(boolean.class);
                            mc.body(bc -> bc.return_(Const.of(false)));
                        });
                    });
        }

    }

    @BuildStep
    ServiceProviderBuildItem registerClientListener(Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome) {
        if (!restClientPresent(capabilities,
                curateOutcome.getApplicationModel().getDependencies())) {
            // Server-only native builds must not register a service whose
            // interface is absent from the runtime image.
            return null;
        }
        return new ServiceProviderBuildItem(
                "org.eclipse.microprofile.rest.client.spi.RestClientListener",
                "io.hyperfoil.tools.jjq.quarkus.runtime.JjqClientListener");
    }

    private static void validateClientMapperMethod(MethodInfo method) {
        if (!Modifier.isStatic(method.flags()) || !Modifier.isPublic(method.flags())) {
            throw new IllegalStateException("@ClientObjectMapper method " + method
                    + " must be public static");
        }
        if (!method.returnType().name().toString().equals(JqMapper.class.getName())) {
            throw new IllegalStateException("@ClientObjectMapper method " + method
                    + " must return JqMapper");
        }
        if (method.parametersCount() > 1
                || (method.parametersCount() == 1 && !method.parameterType(0).name()
                        .toString().equals(JqMapper.class.getName()))) {
            throw new IllegalStateException("@ClientObjectMapper method " + method
                    + " must take no arguments or one JqMapper");
        }
    }

    private static MethodInfo inheritedClientMapper(ClassInfo client,
            Map<String, MethodInfo> mapperMethods, IndexView index) {
        Set<DotName> seen = new LinkedHashSet<>();
        ArrayDeque<DotName> queue = new ArrayDeque<>();
        queue.add(client.name());
        while (!queue.isEmpty()) {
            DotName name = queue.poll();
            if (!seen.add(name)) continue;
            MethodInfo mapper = mapperMethods.get(name.toString());
            if (mapper != null) return mapper;
            ClassInfo info = index.getClassByName(name);
            if (info != null) {
                for (DotName parent : info.interfaceNames()) {
                    queue.add(parent);
                }
            }
        }
        return null;
    }

    /**
     * Generate direct constructors for {@code @CustomSerialization} /
     * {@code @CustomDeserialization} functions (issue #296). The registry
     * keys method ids and class names; no runtime annotation or constructor
     * reflection remains.
     */
    @BuildStep
    void generateCustomizationRegistry(CombinedIndexBuildItem combinedIndex,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans) {
        List<CustomizationEntry> entries = new ArrayList<>();
        collectCustomizationEntries(combinedIndex.getIndex(), CUSTOM_SERIALIZATION,
                true, entries);
        collectCustomizationEntries(combinedIndex.getIndex(), CUSTOM_DESERIALIZATION,
                false, entries);

        Map<String, List<CustomizationEntry>> byPackage = new LinkedHashMap<>();
        for (CustomizationEntry entry : entries) {
            byPackage.computeIfAbsent(entry.packageName(), key -> new ArrayList<>()).add(entry);
        }
        ClassOutput output = new GeneratedBeanGizmo2Adaptor(generatedBeans);
        for (var group : byPackage.entrySet()) {
            List<CustomizationEntry> packageEntries = group.getValue();
            Gizmo.create(output).withDebugInfo(false).withParameters(false)
                    .class_(className(group.getKey(), CUSTOMIZATION_REGISTRY_NAME), cc -> {
                        cc.implements_(JjqCustomizationRegistry.class);
                        cc.addAnnotation(Singleton.class);
                        cc.defaultConstructor();
                        emitCustomizationLookup(cc, "serializer", true, packageEntries);
                        emitCustomizationLookup(cc, "deserializer", false, packageEntries);
                        cc.method("isEmpty", mc -> {
                            mc.returning(boolean.class);
                            mc.body(bc -> bc.return_(Const.of(false)));
                        });
                    });
        }
    }

    private static String className(String packageName, String simpleName) {
        return packageName == null || packageName.isEmpty()
                ? simpleName : packageName + '.' + simpleName;
    }

    private static void collectCustomizationEntries(IndexView index, DotName annotation,
            boolean serialize, List<CustomizationEntry> entries) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        for (AnnotationInstance instance : index.getAnnotations(annotation)) {
            AnnotationValue value = instance.value();
            if (value == null || value.kind() != AnnotationValue.Kind.CLASS) continue;
            String functionName = value.asClass().name().toString();
            Class<?> functionClass;
            try {
                functionClass = Class.forName(functionName, false, loader);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("Cannot load custom mapper function "
                        + functionName, e);
            }
            if (!java.util.function.BiFunction.class.isAssignableFrom(functionClass)
                    || functionClass.isInterface()
                    || Modifier.isAbstract(functionClass.getModifiers())
                    || !Modifier.isPublic(functionClass.getModifiers())) {
                throw new IllegalStateException(annotation + " function " + functionName
                        + " must be a public concrete BiFunction");
            }
            try {
                functionClass.getConstructor();
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(annotation + " function " + functionName
                        + " must have a public no-arg constructor", e);
            }
            AnnotationTarget target = instance.target();
            String key;
            String owner;
            if (target.kind() == AnnotationTarget.Kind.METHOD) {
                key = methodId(target.asMethod());
                owner = target.asMethod().declaringClass().name().toString();
            } else if (target.kind() == AnnotationTarget.Kind.CLASS) {
                key = target.asClass().name().toString();
                owner = key;
            } else {
                continue;
            }
            String targetPackage = packageOf(owner);
            requireAccessible(functionClass, targetPackage, "custom mapper function");
            entries.add(new CustomizationEntry(targetPackage, key, serialize, functionClass));
        }
    }

    private static void requireAccessible(Class<?> type, String generatedPackage, String what) {
        for (Class<?> current = type; current != null; current = current.getEnclosingClass()) {
            int modifiers = current.getModifiers();
            if (Modifier.isPrivate(modifiers)) {
                throw new IllegalStateException(what + " " + type.getName()
                        + " is private; the generated registry cannot access it");
            }
            if (!Modifier.isPublic(modifiers)
                    && !current.getPackageName().equals(generatedPackage)) {
                throw new IllegalStateException(what + " " + type.getName()
                        + " is not public and lives in another package; make it public");
            }
        }
    }

    private static String packageOf(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? "" : className.substring(0, dot);
    }

    private static void emitCustomizationLookup(
            io.quarkus.gizmo2.creator.ClassCreator cc, String name, boolean serialize,
            List<CustomizationEntry> entries) {
        cc.method(name, mc -> {
            mc.returning(java.util.function.BiFunction.class);
            var key = mc.parameter("key", String.class);
            mc.body(bc -> {
                for (CustomizationEntry entry : entries) {
                    if (entry.serialize() != serialize) continue;
                    bc.if_(bc.invokeVirtual(MethodDesc.of(String.class, "equals",
                                    boolean.class, Object.class),
                            Const.of(entry.key()), key),
                            then -> then.return_(then.new_(entry.functionClass())));
                }
                bc.return_(Const.ofNull(java.util.function.BiFunction.class));
            });
        });
    }

    private static String methodId(MethodInfo method) {
        String[] params = new String[method.parametersCount()];
        for (int i = 0; i < params.length; i++) {
            params[i] = binaryName(method.parameterType(i));
        }
        return JjqEndpointKeys.methodId(method.declaringClass().name().toString(),
                method.name(), params);
    }

    private static String binaryName(Type type) {
        if (type.kind() == Type.Kind.ARRAY) {
            var array = type.asArrayType();
            // Jandex's constituent() is the innermost element type;
            // component() is one dimension down. dimensions() carries the
            // full rank.
            return "[".repeat(array.dimensions()) + elementDescriptor(array.constituent());
        }
        return type.name().toString();
    }

    private static String elementDescriptor(Type element) {
        return switch (element.kind()) {
            case PRIMITIVE -> String.valueOf(primitiveDescriptor(
                    element.asPrimitiveType().primitive()));
            default -> "L" + element.name() + ";";
        };
    }

    private static char primitiveDescriptor(org.jboss.jandex.PrimitiveType.Primitive primitive) {
        return switch (primitive) {
            case BOOLEAN -> 'Z';
            case BYTE -> 'B';
            case CHAR -> 'C';
            case SHORT -> 'S';
            case INT -> 'I';
            case LONG -> 'J';
            case FLOAT -> 'F';
            case DOUBLE -> 'D';
        };
    }

    @BuildStep
    void discoverMappedTypes(CombinedIndexBuildItem combinedIndex,
            BuildProducer<JjqMappedTypeBuildItem> mappedTypes) {
        for (String className : annotatedClassNames(combinedIndex.getIndex(), JQ_MAPPED)) {
            mappedTypes.produce(new JjqMappedTypeBuildItem(className, mappingClassNameFor(className)));
        }
    }

    /**
     * Resolve {@code quarkus.jjq.rest-replacement} once for the whole
     * augmentation (issue #282): an explicit configuration value always
     * wins; when unset, replacement stays on only if no other JSON REST
     * engine is present, so a coexisting JSON-B extension keeps serving
     * its models.
     */
    @BuildStep
    JjqRestReplacementBuildItem resolveRestReplacement(JjqBuildTimeConfig config,
            CurateOutcomeBuildItem curateOutcome) {
        Optional<Boolean> configured = config.restReplacement();
        boolean jsonEngine = anyJsonRestEnginePresent(curateOutcome.getApplicationModel().getDependencies());
        if (configured.isEmpty() && jsonEngine) {
            LOG.debug("jjq: quarkus.jjq.rest-replacement defaults to false because another"
                    + " JSON REST engine is present; set it explicitly to override");
        }
        return new JjqRestReplacementBuildItem(restReplacementEnabled(configured, jsonEngine));
    }

    /**
     * Explicit configuration wins; otherwise REST replacement is on unless
     * another JSON REST engine can serve the same models.
     */
    static boolean restReplacementEnabled(Optional<Boolean> explicit, boolean jsonEnginePresent) {
        return explicit.orElse(!jsonEnginePresent);
    }

    /**
     * Record the resolved mode as a singleton bean for the runtime
     * providers (issue #282). Static init keeps it fixed at build time in
     * JVM and native-image runs.
     */
    @BuildStep
    @Record(ExecutionTime.STATIC_INIT)
    SyntheticBeanBuildItem recordRestReplacementMode(JjqRestReplacementBuildItem mode,
            JjqConfigRecorder recorder) {
        return SyntheticBeanBuildItem.configure(JjqRestReplacementMode.class)
                .scope(Singleton.class)
                .runtimeValue(recorder.restReplacementMode(mode.enabled()))
                .unremovable()
                .done();
    }

    /**
     * Record whether any {@code @SecureField} exists, so applications that
     * never use role filtering keep generated mappings and direct
     * serialization (issue #296).
     */
    @BuildStep
    @Record(ExecutionTime.STATIC_INIT)
    SyntheticBeanBuildItem recordSecureSerializationMode(CombinedIndexBuildItem combinedIndex,
            JjqConfigRecorder recorder) {
        boolean present = !combinedIndex.getIndex().getAnnotations(SECURE_FIELD).isEmpty();
        return SyntheticBeanBuildItem.configure(JjqSecureSerializationMode.class)
                .scope(Singleton.class)
                .runtimeValue(recorder.secureSerializationMode(present))
                .unremovable()
                .done();
    }

    /**
     * Record whether any view annotation ({@code @JqView}, {@code @JsonView})
     * or custom bridge/customizer exists, so applications without views skip
     * the per-request view cache lookup completely.
     */
    @BuildStep
    @Record(ExecutionTime.STATIC_INIT)
    SyntheticBeanBuildItem recordViewMode(CombinedIndexBuildItem combinedIndex,
            JjqConfigRecorder recorder) {
        IndexView index = combinedIndex.getIndex();
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        boolean present = !index.getAnnotations(JQ_VIEW).isEmpty()
                || !index.getAnnotations(JSON_VIEW).isEmpty()
                || anyCustomBridgeInIndex(index, cl)
                || !index.getAllKnownImplementors(JQ_MAPPER_CUSTOMIZER).isEmpty();
        return SyntheticBeanBuildItem.configure(JjqViewMode.class)
                .scope(Singleton.class)
                .runtimeValue(recorder.viewMode(present))
                .unremovable()
                .done();
    }

    private static boolean anyCustomBridgeInIndex(IndexView index, ClassLoader cl) {
        if (customBridgePresent(index, cl)) {
            return true;
        }
        Set<String> builtIns = builtInBridgeClassNames();
        for (org.jboss.jandex.ClassInfo info : index.getAllKnownImplementors(ANNOTATION_BRIDGE)) {
            if (!Modifier.isAbstract(info.flags()) && !info.isInterface()
                    && !builtIns.contains(info.name().toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Discover the REST model closure once (issue #280): the scan walks
     * every JAX-RS HTTP method annotation in the combined index and
     * computes the transitive type closure — work that three build steps
     * previously repeated. Produced only while rest-replacement is
     * enabled; consumers read it through
     * {@link JjqRestModelsBuildItem#single}.
     */
    @BuildStep
    void discoverRestModels(JjqRestReplacementBuildItem restReplacement,
            CombinedIndexBuildItem combinedIndex,
            BuildProducer<JjqRestModelsBuildItem> restModels) {
        if (!restReplacement.enabled()) {
            return;
        }
        restModels.produce(new JjqRestModelsBuildItem(
                RestModelDiscovery.discover(combinedIndex.getIndex())));
    }

    @BuildStep
    void discoverPolyFamilies(JjqRestReplacementBuildItem restReplacement,
            CombinedIndexBuildItem combinedIndex,
            List<JjqRestModelsBuildItem> restModelItems,
            BuildProducer<JjqPolyFamilyBuildItem> families) {
        IndexView index = combinedIndex.getIndex();
        Set<String> seen = new LinkedHashSet<>();
        for (DotName name : List.of(JQ_TYPE, JQ_KEYS, JSONB_TYPE_INFO)) {
            for (String className : annotatedClassNames(index, name)) {
                if (seen.add(className)) {
                    families.produce(new JjqPolyFamilyBuildItem(className));
                }
            }
        }
        if (restReplacement.enabled()) {
            Set<String> restModels = JjqRestModelsBuildItem.single(restModelItems).allModelTypes();
            for (String className : annotatedClassNames(index, JSON_TYPE_INFO)) {
                if (restModels.contains(className) && seen.add(className)) {
                    families.produce(new JjqPolyFamilyBuildItem(className));
                }
            }
        }
    }

    /**
     * Fail the build when a discriminator wire value cannot match its
     * enum-typed discriminator field (issue #201): typos and dead derived
     * values surface here instead of as runtime unknown-value failures.
     * Explicit mappings keep overriding everything; this step only
     * verifies values against the enum, never invents mappings. Warn-only
     * gates stay elsewhere — a violation here is always an error.
     */
    @BuildStep
    void validatePolyEnumMappings(ValidationPhaseBuildItem validationPhase,
            CombinedIndexBuildItem combinedIndex,
            BuildProducer<ValidationPhaseBuildItem.ValidationErrorBuildItem> validationErrors) {
        for (String violation : polyEnumViolations(combinedIndex.getIndex())) {
            validationErrors.produce(new ValidationPhaseBuildItem.ValidationErrorBuildItem(
                    new ConfigurationException(violation)));
        }
    }

    /**
     * Verify discriminator wire values against enum-typed discriminator
     * fields, purely over Jandex (issue #201): no reflection, no
     * classloading. Pure function of the index for unit testing.
     *
     * <p>Mirrors the runtime rule in {@code PolyMapping} (derived wire
     * values are {@code @JqName} values else simple names; explicit
     * mappings override) and adds the check the runtime cannot do
     * cheaply: every wire value must name a constant of the enum where
     * the discriminator field is enum-typed. Non-enum, injected
     * (non-{@code existingProperty}), and unresolvable families keep
     * today's behavior untouched.</p>
     *
     * @param index the application index (non-null)
     * @return violation messages, empty when every checkable family is clean
     */
    static List<String> polyEnumViolations(IndexView index) {
        var violations = new ArrayList<String>();
        for (AnnotationInstance spec : index.getAnnotations(JQ_TYPE)) {
            if (spec.target().kind() != AnnotationTarget.Kind.CLASS) continue;
            DotName base = spec.target().asClass().name();
            boolean existingProperty = spec.value("existingProperty") != null
                    && spec.value("existingProperty").asBoolean();
            if (!existingProperty) continue;
            String discriminator = spec.value("discriminator") != null
                    ? spec.value("discriminator").asString()
                    : "type";
            // Explicit wire values, or derived from the members below.
            var explicit = new java.util.LinkedHashMap<String, String>();
            if (spec.value("mappings") != null) {
                for (AnnotationInstance mapping : spec.value("mappings").asNestedArray()) {
                    if (mapping.value("value") == null || mapping.value("type") == null) continue;
                    explicit.put(mapping.value("value").asString(),
                            mapping.value("type").asClass().name().toString());
                }
            }
            var members = new ArrayList<org.jboss.jandex.ClassInfo>();
            org.jboss.jandex.ClassInfo baseInfo = index.getClassByName(base);
            if (baseInfo != null && baseInfo.isSealed()) {
                // Authoritative permits set; an unresolvable member means
                // incomplete info, so the family keeps today's behavior.
                boolean complete = true;
                for (DotName permitted : baseInfo.permittedSubclasses()) {
                    org.jboss.jandex.ClassInfo member = index.getClassByName(permitted);
                    if (member == null) {
                        complete = false;
                        break;
                    }
                    members.add(member);
                }
                if (!complete) continue;
            } else {
                members.addAll(index.getAllKnownSubclasses(base));
            }
            if (members.isEmpty()) continue;
            // The enum behind the discriminator field, when every
            // declaring member agrees on one; disagreeing or absent
            // fields keep today's behavior (with an ambiguity error for
            // genuine disagreement).
            String enumName = null;
            boolean ambiguous = false;
            for (org.jboss.jandex.ClassInfo member : members) {
                org.jboss.jandex.FieldInfo field = null;
                for (org.jboss.jandex.FieldInfo candidate : member.fields()) {
                    if (candidate.name().equals(discriminator)) {
                        field = candidate;
                        break;
                    }
                }
                if (field == null || field.type().kind() != org.jboss.jandex.Type.Kind.CLASS) continue;
                DotName fieldType = field.type().asClassType().name();
                org.jboss.jandex.ClassInfo fieldInfo = index.getClassByName(fieldType);
                if (fieldInfo == null || !fieldInfo.isEnum()) continue;
                if (enumName == null) {
                    enumName = fieldType.toString();
                } else if (!enumName.equals(fieldType.toString())) {
                    ambiguous = true;
                }
            }
            if (ambiguous) {
                violations.add("jjq: @" + base + " discriminator '" + discriminator
                        + "' has mismatched enum types across variants;"
                        + " declare mappings explicitly");
                continue;
            }
            if (enumName == null) continue;
            var constants = new java.util.HashSet<String>();
            org.jboss.jandex.ClassInfo enumInfo = index.getClassByName(DotName.createSimple(enumName));
            if (enumInfo != null) {
                for (org.jboss.jandex.FieldInfo constant : enumInfo.fields()) {
                    if (constant.isEnumConstant()) constants.add(constant.name());
                }
            }
            if (explicit.isEmpty()) {
                for (org.jboss.jandex.ClassInfo member : members) {
                    String wire = polyWireValue(member);
                    if (!constants.contains(wire)) {
                        violations.add("jjq: @" + base + " discriminator '" + discriminator
                                + "' value '" + wire + "' is not a constant of " + enumName
                                + "; declare mappings explicitly");
                    }
                }
            } else {
                for (var entry : explicit.entrySet()) {
                    if (!constants.contains(entry.getKey())) {
                        violations.add("jjq: @" + base + " discriminator '" + discriminator
                                + "' value '" + entry.getKey() + "' is not a constant of "
                                + enumName);
                    }
                }
            }
        }
        return violations;
    }

    /**
     * Mirror of {@code PolyMapping.polyWireValue} over Jandex: an explicit
     * {@code @JqName} value, else the simple class name.
     */
    static String polyWireValue(org.jboss.jandex.ClassInfo member) {
        AnnotationInstance rename = member.declaredAnnotation(JQ_NAME);
        if (rename != null && rename.value() != null && !rename.value().asString().isEmpty()) {
            return rename.value().asString();
        }
        return member.name().local();
    }

    /**
     * Whether the Jandex class info declares any of the given annotations —
     * on the class, its methods (parameters included), its fields, or its
     * record components (issue #279): {@link org.jboss.jandex.ClassInfo#annotations()}
     * carries every annotation declared within the class, all targets. The
     * necessary condition for classloading an enum candidate: the
     * enum-handler resolution reads native annotations plus whatever the
     * active bridges declare, and an enum carrying none of them can never
     * resolve handlers.
     */
    static boolean carriesAnyAnnotation(org.jboss.jandex.ClassInfo clazz, Set<DotName> names) {
        for (AnnotationInstance instance : clazz.annotations()) {
            if (names.contains(instance.name())) return true;
        }
        return false;
    }

    /**
     * Class names carrying an annotation (Jandex dotted form, CLASS targets
     * only — the shape every jjq annotation uses).
     */
    private static List<String> annotatedClassNames(IndexView index, DotName annotation) {
        List<String> names = new ArrayList<>();
        for (AnnotationInstance instance : index.getAnnotations(annotation)) {
            if (instance.target().kind() == AnnotationTarget.Kind.CLASS) {
                names.add(instance.target().asClass().name().toString());
            }
        }
        return names;
    }

    /**
     * Test/legacy entry point assuming default (case-sensitive) enum binding.
     */
    void discoverEnumBindings(CombinedIndexBuildItem combinedIndex,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<JjqEnumBindingBuildItem> enumBindings,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans,
            BuildProducer<ReflectiveClassBuildItem> reflective) {
        discoverEnumBindings(false, combinedIndex, curateOutcome, enumBindings,
                generatedBeans, reflective);
    }

    @BuildStep
    void discoverEnumBindings(JjqBuildTimeConfig config, CombinedIndexBuildItem combinedIndex,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<JjqEnumBindingBuildItem> enumBindings,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans,
            BuildProducer<ReflectiveClassBuildItem> reflective) {
        discoverEnumBindings(config.acceptCaseInsensitiveEnums(), combinedIndex,
                curateOutcome, enumBindings, generatedBeans, reflective);
    }

    private void discoverEnumBindings(boolean caseInsensitiveEnums,
            CombinedIndexBuildItem combinedIndex, CurateOutcomeBuildItem curateOutcome,
            BuildProducer<JjqEnumBindingBuildItem> enumBindings,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans,
            BuildProducer<ReflectiveClassBuildItem> reflective) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (caseInsensitiveEnums) {
            // Compiled enum bindings read exact wire names; the mapper would
            // skip them when case-insensitive matching is enabled (#295 review).
            LOG.debug("jjq: case-insensitive enums enabled, skipping generated enum bindings");
            return;
        }
        if (customBridgePresent(combinedIndex.getIndex(), cl)) {
            // Custom bridges are invisible to this codegen: a baked enum wire
            // name could disagree with the bridge used at runtime, so the
            // reflective path (which sees every bridge) keeps ownership.
            LOG.debug("jjq: custom AnnotationBridge present, skipping generated enum bindings");
            return;
        }
        List<String> selectedBridges = activeBridgeClassNames(
                curateOutcome.getApplicationModel().getDependencies(), cl);
        List<AnnotationBridge> bridges = new ArrayList<>();
        for (String name : selectedBridges) {
            try {
                Class<?> cls = Class.forName(name, true, cl);
                bridges.add((AnnotationBridge) cls.getDeclaredConstructor().newInstance());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("jjq: cannot instantiate annotation bridge " + name
                        + " — check the bridge module dependency or service registration", e);
            }
        }
        ClassOutput output = new GeneratedBeanGizmo2Adaptor(generatedBeans);
        // Issue #279: pre-filter via Jandex before Class.forName. The
        // combined index carries hundreds of library enums (Quarkus, Vert.x,
        // Netty, Hibernate, ...) that never carry bridge annotations;
        // classloading and reflectively scanning each is pure augmentation
        // cost. A candidate is loaded only when Jandex reports a
        // handler-relevant annotation — native @JqEnum/@JqName, or any
        // annotation the active bridges declare. A bridge with an unknown
        // annotation set (empty) disables the filter: every candidate is
        // scanned reflectively, exactly as before.
        Set<DotName> handlerAnnotations = new LinkedHashSet<>();
        handlerAnnotations.add(JQ_ENUM);
        handlerAnnotations.add(JQ_NAME);
        boolean prefilter = true;
        for (AnnotationBridge bridge : bridges) {
            Set<String> bridgeNames = bridge.annotationNames();
            if (bridgeNames.isEmpty()) {
                prefilter = false;
                break;
            }
            for (String name : bridgeNames) {
                handlerAnnotations.add(DotName.createSimple(name));
            }
        }
        for (var clazz : combinedIndex.getIndex().getKnownClasses()) {
            if (!clazz.isEnum() || clazz.name().toString().startsWith("java.")) {
                continue;
            }
            if (prefilter && !carriesAnyAnnotation(clazz, handlerAnnotations)) {
                continue;
            }
            String enumName = clazz.name().toString();
            Class<?> enumType;
            try {
                enumType = Class.forName(enumName, false, cl);
            } catch (ClassNotFoundException | LinkageError e) {
                continue;
            }
            if (!enumType.isEnum()) {
                continue;
            }
            TypeConverter.EnumHandlers handlers;
            try {
                var resolved = TypeConverter.resolveEnumHandlers(enumType, bridges);
                if (resolved.isEmpty()) {
                    continue;
                }
                handlers = resolved.get();
            } catch (JqMapperException e) {
                // Malformed bridge metadata: keep the reflective timing
                // (failure at first use) instead of failing the build.
                registerReflectiveEnum(reflective, enumName,
                        "jjq: enum handler metadata could not be resolved");
                continue;
            }
            try {
                generateEnumBinding(output, enumType, handlers);
            } catch (IllegalArgumentException e) {
                LOG.warnf("jjq: %s, type will use reflection-based enum handling", e.getMessage());
                registerReflectiveEnum(reflective, enumName,
                        "jjq: enum uses the reflection-based fallback");
                continue;
            }
            enumBindings.produce(new JjqEnumBindingBuildItem(enumName, enumBindingClassNameFor(enumName)));
        }
    }

    private static void registerReflectiveEnum(BuildProducer<ReflectiveClassBuildItem> reflective,
            String enumName, String reason) {
        reflective.produce(ReflectiveClassBuildItem.builder(enumName)
                .methods().constructors().fields().reason(reason).build());
    }

    /**
     * Emit a compiled enum binding: direct accessor/creator calls with the
     * same failure attribution as the reflective path. Anything this method
     * cannot express (lenient enums, non-public members, generic creator
     * arguments, self-returning accessors) throws, and the caller keeps the
     * reflective fallback — never silently partial.
     *
     * @param output    where the generated class bytes go
     * @param enumType  the bound enum class (already loaded)
     * @param handlers  the resolved description (creator required)
     */
    static void generateEnumBinding(ClassOutput output, Class<?> enumType, TypeConverter.EnumHandlers handlers) {
        if (handlers.creator() == null) {
            throw new IllegalArgumentException(
                    "jjq: enum binding needs a creator for " + enumType.getName());
        }
        if (handlers.leniency() != null) {
            throw new IllegalArgumentException(
                    "jjq: lenient enums use the reflective path: " + enumType.getName());
        }
        if (!java.lang.reflect.Modifier.isPublic(enumType.getModifiers())) {
            throw new IllegalArgumentException(
                    "jjq: enum must be public for direct binding: " + enumType.getName());
        }
        java.lang.reflect.Method accessor = handlers.valueAccessor();
        if (accessor != null) {
            if (!java.lang.reflect.Modifier.isPublic(accessor.getModifiers())) {
                throw new IllegalArgumentException(
                        "jjq: value accessor must be public for direct binding: " + enumType.getName());
            }
            if (accessor.getReturnType().isPrimitive()) {
                throw new IllegalArgumentException(
                        "jjq: primitive-returning accessors use the reflective path: " + enumType.getName());
            }
        }
        // Enum constructors are implicitly private (explicit public or
        // protected is a compile error), so direct construction from
        // generated code is never valid: constructor creators stay on the
        // reflective path, which already handles accessibility.
        if (handlers.creator() instanceof java.lang.reflect.Constructor<?>) {
            throw new IllegalArgumentException(
                    "jjq: constructor creators use the reflective path: " + enumType.getName());
        }
        java.lang.reflect.Member member = (java.lang.reflect.Member) handlers.creator();
        if (!java.lang.reflect.Modifier.isPublic(member.getModifiers())) {
            throw new IllegalArgumentException(
                    "jjq: creator must be public for direct binding: " + enumType.getName());
        }
        if (!(handlers.creatorArgType() instanceof Class<?> argClass)) {
            throw new IllegalArgumentException(
                    "jjq: generic creator arguments use the reflective path: " + enumType.getName());
        }
        // Resolved once here, baked as a constant: the generated code never
        // re-resolves the kind per conversion.
        TypeConverter.Kind argKind = TypeConverter.resolveKind(argClass, argClass);
        String creatorName = ((java.lang.reflect.Method) handlers.creator()).getName();
        String failureMessage = "Failed to invoke @JsonCreator for " + enumType.getName();
        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(enumBindingClassNameFor(enumType.getName()), cc -> {
            cc.defaultConstructor();
            cc.implements_(EnumBinding.class);
            cc.method("type", mc -> {
                mc.returning(Class.class);
                mc.body(bc -> bc.return_(Const.of(enumType)));
            });
            cc.method("read", mc -> {
                // Erased signature (Enum, not E): the JVM resolves
                // interface dispatch by exact descriptor, so a covariant
                // return here would need a synthetic bridge method.
                mc.returning(Enum.class);
                var value = mc.parameter("value", JqValue.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar arg = bc.localVar("arg", bc.invokeStatic(
                            MethodDesc.of(TypeConverter.class, "convert", Object.class, JqValue.class,
                                    TypeConverter.Kind.class, Class.class, java.lang.reflect.Type.class,
                                    JqMapper.class),
                            List.of(value, Const.of(argKind),
                                    Const.of(argClass), Const.of(argClass), mapper)));
                    LocalVar typed = bc.localVar("typed", bc.cast(arg, argClass));
                    bc.try_(tc -> {
                        tc.body(b -> b.return_(b.invokeStatic(
                                MethodDesc.of(enumType, creatorName, enumType, argClass),
                                List.of(typed))));
                        tc.catch_(RuntimeException.class, "e", (b2, ex) -> b2.throw_(
                                b2.new_(ClassDesc.of(
                                        "io.hyperfoil.tools.jjq.mapper.JqMapperException"),
                                        List.of(Const.of(failureMessage),
                                                b2.cast(ex, Throwable.class)))));
                    });
                });
            });
            cc.method("write", mc -> {
                mc.returning(JqValue.class);
                var value = mc.parameter("value", Enum.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar bound = bc.localVar("bound", bc.cast(value, enumType));
                    if (accessor != null) {
                        LocalVar wire = bc.localVar("wire", bc.invokeVirtual(
                                MethodDesc.of(enumType, accessor.getName(), accessor.getReturnType()), bound));
                        bc.if_(bc.isNull(wire), then -> emitWriteFallback(then, bound, handlers));
                        if (enumType.isAssignableFrom(accessor.getReturnType())) {
                            bc.if_(bc.invokeVirtual(
                                    MethodDesc.of(Enum.class, "equals", boolean.class, Object.class),
                                    bound, wire),
                                    then -> emitWriteFallback(then, bound, handlers));
                        }
                        bc.return_(bc.invokeStatic(
                                MethodDesc.of(TypeConverter.class, "toJqValue", JqValue.class, Object.class,
                                        JqMapper.class),
                                List.of(wire, mapper)));
                    } else {
                        emitWriteFallback(bc, bound, handlers);
                    }
                });
            });
        });
    }

    /**
     * Reader class name for a bound type, colocated in the type's package
     * like {@code _JqMapping} classes (same package keeps the canonical
     * constructor accessible; nested {@code $} becomes {@code _}).
     *
     * @param className the Jandex dotted class name (nested classes use {@code $})
     * @return the generated reader class name
     */
    public static String directReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_DirectReader";
    }

    /** Reader generation caps at 64 fields: method bytecode grows linearly
     * per field, and this keeps the hottest method an order of magnitude
     * under the 64KB method limit. Wider records keep the existing path. */
    static final int DIRECT_READER_MAX_FIELDS = 64;
    /**
     * Readers at or below this width keep the single-method shape
     * byte-identical; wider readers split field decoding into per-field
     * helpers so every method stays far below the JIT's huge-method
     * budget (a 64-field single body exceeds it and never compiles).
     */
    static final int GROUPED_ABOVE_FIELDS = 32;

    /**
     * Readers with more keys than this dispatch through the cursor's
     * open-addressing slot table instead of the linear hash scan: past
     * roughly eight keys the average linear compares cost more than one
     * mixed-hash lookup, and out-of-order documents pay it on every key.
     * At or below the threshold readers keep the linear path, so their
     * emission stays byte-identical.
     */
    static final int KEY_TABLE_ABOVE_KEYS = 8;

    private static final DotName JAX_GET = DotName.createSimple("jakarta.ws.rs.GET");
    private static final DotName JAX_POST = DotName.createSimple("jakarta.ws.rs.POST");
    private static final DotName JAX_PUT = DotName.createSimple("jakarta.ws.rs.PUT");
    private static final DotName JAX_PATCH = DotName.createSimple("jakarta.ws.rs.PATCH");
    private static final DotName JAX_DELETE = DotName.createSimple("jakarta.ws.rs.DELETE");
    private static final DotName JAX_HEAD = DotName.createSimple("jakarta.ws.rs.HEAD");
    private static final DotName JAX_OPTIONS = DotName.createSimple("jakarta.ws.rs.OPTIONS");
    private static final DotName REGISTER_REST_CLIENT = DotName.createSimple(
            "org.eclipse.microprofile.rest.client.inject.RegisterRestClient");

    /** HTTP methods whose client return type carries a response body. */
    private static final List<DotName> CLIENT_RESPONSE_METHODS = List.of(
            JAX_GET, JAX_POST, JAX_PUT, JAX_PATCH, JAX_DELETE, JAX_HEAD, JAX_OPTIONS);

    /**
     * Request-body classification from one pass over the body-carrying
     * HTTP methods (issue #280): direct bodies ({@code X} parameters of
     * {@code @POST}/{@code @PUT}/{@code @PATCH} resource methods), element
     * types of exact {@code List<X>} declarations, and element types of
     * single-dimension {@code X[]} declarations — previously three
     * separate full index scans. Other collection shapes keep the tree
     * path, whose binding builds the declared collection implementation.
     * One reader is generated per type no matter how many endpoints share
     * it; serialization-only models get none.
     */
    record RequestTypes(Set<String> bodies, Set<String> listElements, Set<String> arrayElements) {}

    /**
     * Classify request parameters of every {@code @POST}/{@code @PUT}/
     * {@code @PATCH} resource method plus {@code @RegisterRestClient}
     * response payloads in one index pass.
     *
     * @param index  the application Jandex index
     * @param mapped discovered {@code @JqMapped} class names (Jandex dotted form)
     * @return the three request-target sets, in discovery order
     */
    static RequestTypes requestClassNames(IndexView index, Set<String> mapped) {
        Set<String> bodies = new LinkedHashSet<>();
        Set<String> listElements = new LinkedHashSet<>();
        Set<String> arrayElements = new LinkedHashSet<>();
        for (DotName method : List.of(JAX_POST, JAX_PUT, JAX_PATCH)) {
            for (AnnotationInstance ann : index.getAnnotations(method)) {
                if (ann.target().kind() != AnnotationTarget.Kind.METHOD) continue;
                for (org.jboss.jandex.MethodParameterInfo param : ann.target().asMethod().parameters()) {
                    collectBodyType(param.type(), mapped, bodies, listElements, arrayElements);
                }
            }
        }
        // REST Client responses (issue #296): when rest-replacement is off,
        // @JqMapped response types declared on @RegisterRestClient methods
        // still deserve generated DirectReaders. Async/streaming wrappers
        // unwrap to their payload; Quarkus REST Client feeds Multi elements
        // through the normal per-line reader, so the element reader applies.
        for (AnnotationInstance client : index.getAnnotations(REGISTER_REST_CLIENT)) {
            if (client.target().kind() != AnnotationTarget.Kind.CLASS) continue;
            for (MethodInfo method : client.target().asClass().methods()) {
                if (!hasHttpMethod(method)) continue;
                collectBodyType(unwrapAsync(method.returnType()), mapped, bodies,
                        listElements, arrayElements);
            }
        }
        return new RequestTypes(bodies, listElements, arrayElements);
    }

    /** Whether a client method carries an HTTP method annotation. */
    private static boolean hasHttpMethod(MethodInfo method) {
        for (AnnotationInstance annotation : method.annotations()) {
            if (annotation.target().kind() == AnnotationTarget.Kind.METHOD
                    && CLIENT_RESPONSE_METHODS.contains(annotation.name())) {
                return true;
            }
        }
        return false;
    }

    /** Unwrap async and RestResponse wrappers to the response payload. */
    private static org.jboss.jandex.Type unwrapAsync(org.jboss.jandex.Type type) {
        org.jboss.jandex.Type current = type;
        while (current.kind() == org.jboss.jandex.Type.Kind.PARAMETERIZED_TYPE) {
            org.jboss.jandex.ParameterizedType parameterized = current.asParameterizedType();
            String raw = parameterized.name().toString();
            if (!raw.equals("io.smallrye.mutiny.Uni")
                    && !raw.equals("io.smallrye.mutiny.Multi")
                    && !raw.equals(java.util.concurrent.CompletionStage.class.getName())
                    && !raw.equals(java.util.concurrent.CompletableFuture.class.getName())
                    && !raw.equals("org.jboss.resteasy.reactive.RestResponse")) {
                break;
            }
            List<org.jboss.jandex.Type> args = parameterized.arguments();
            if (args.size() != 1) break;
            current = args.get(0);
        }
        return current;
    }

    /** Classify one body/response type into the direct-reader sets. */
    private static void collectBodyType(org.jboss.jandex.Type type, Set<String> mapped,
            Set<String> bodies, Set<String> listElements, Set<String> arrayElements) {
        switch (type.kind()) {
            case CLASS -> {
                String name = type.asClassType().name().toString();
                if (mapped.contains(name)) bodies.add(name);
            }
            case PARAMETERIZED_TYPE -> {
                org.jboss.jandex.ParameterizedType pt = type.asParameterizedType();
                List<org.jboss.jandex.Type> args = pt.arguments();
                if (!java.util.List.class.getName().equals(pt.name().toString())
                        || args.size() != 1
                        || args.get(0).kind() != org.jboss.jandex.Type.Kind.CLASS) {
                    return;
                }
                String name = args.get(0).asClassType().name().toString();
                if (mapped.contains(name)) listElements.add(name);
            }
            case ARRAY -> {
                org.jboss.jandex.Type component = type.asArrayType().component();
                if (component.kind() != org.jboss.jandex.Type.Kind.CLASS) return;
                String name = component.asClassType().name().toString();
                if (mapped.contains(name)) arrayElements.add(name);
            }
            default -> { }
        }
    }

    /**
     * Emit a direct byte-to-record reader for one eligible flat record.
     * Anything this method cannot express throws, and the caller keeps the
     * existing strict parse-plus-map path — never silently partial.
     *
     * <p>Eligibility beyond the schema (which already pins binding rules):
     * the record and its canonical constructor must be invocable from the
     * colocated reader (public or package-visible, never private) and the
     * field count must fit the method-size budget. Aliased fields dispatch
     * through an expanded key table (primaries first, then aliases);
     * plain-enum and nested-eligible RECORD fields were verified by the
     * schema's recursive eligibility.</p>
     *
     * @param output where the generated class bytes go
     * @param type   the bound record class (already loaded)
     * @param schema the compiled binding schema (must be eligible)
     */
    public static void generateDirectReader(ClassOutput output, Class<?> type, BindingSchema schema) {
        generateDirectReader(output, type, schema, JjqProcessor::directReaderClassNameFor);
    }

    /**
     * Emit a direct byte-to-record or POJO reader using a custom class-name
     * mapping (used by {@link JsonbBytecodeGenerator} to emit distinct
     * {@code _JsonbDirectReader} classes alongside native readers).
     *
     * @param output        where the generated class bytes go
     * @param type          the bound record or POJO class (already loaded)
     * @param schema        the compiled binding schema (must be eligible)
     * @param readerNameFor maps a target class name to its generated reader class name
     */
    public static void generateDirectReader(ClassOutput output, Class<?> type, BindingSchema schema,
            java.util.function.Function<String, String> readerNameFor) {
        String name = type.getName();
        boolean pojo = !type.isRecord();
        if (pojo && schema.construction() != BindingSchema.Construction.POJO) {
            throw new IllegalArgumentException(
                    "jjq: direct readers serve flat records and POJOs: " + name);
        }
        if (!schema.eligibleForDirectReader()) {
            throw new IllegalArgumentException("jjq: " + name + " is not direct-reader eligible: "
                    + String.join("; ", schema.ineligibilityReasons()));
        }
        if (Modifier.isPrivate(type.getModifiers())) {
            throw new IllegalArgumentException(
                    "jjq: private types use the reflective path: " + name);
        }
        List<BindingSchema.Field> fields = schema.fields();
        if (fields.size() > DIRECT_READER_MAX_FIELDS) {
            throw new IllegalArgumentException("jjq: " + name + " has " + fields.size()
                    + " fields, readers support up to " + DIRECT_READER_MAX_FIELDS);
        }
        for (BindingSchema.Field field : fields) {
            if (BindingSchema.isDirectScalar(field.kind())
                    || field.kind() == TypeConverter.Kind.ENUM
                    || field.kind() == TypeConverter.Kind.RECORD) {
                continue;
            }
            switch (field.kind()) {
                case LIST, SET, ARRAY -> {
                    if (BindingSchema.isPrimitiveArray(field.kind(), field.javaType())) {
                        break;
                    }
                    Class<?> element = BindingSchema.collectionElementClass(field);
                    if (element == null) {
                        throw new IllegalArgumentException("jjq: field '" + field.wireName()
                                + "' of " + name + " has an unsupported collection declaration "
                                + field.javaType().getName());
                    }
                    TypeConverter.Kind ek = TypeConverter.resolveKind(element, element);
                    if (!BindingSchema.isDirectScalar(ek) && ek != TypeConverter.Kind.ENUM
                            && ek != TypeConverter.Kind.RECORD) {
                        throw new IllegalArgumentException(
                                "jjq: field '" + field.wireName() + "' of " + name
                                        + " has element kind " + ek);
                    }
                }
                case MAP -> {
                    Class<?> valClass = BindingSchema.mapValueClass(field);
                    if (valClass == null) {
                        throw new IllegalArgumentException("jjq: field '" + field.wireName()
                                + "' of " + name + " has an unsupported map declaration "
                                + field.javaType().getName());
                    }
                    TypeConverter.Kind vk = TypeConverter.resolveKind(valClass, valClass);
                    if (!BindingSchema.isDirectScalar(vk) && vk != TypeConverter.Kind.ENUM
                            && vk != TypeConverter.Kind.RECORD) {
                        throw new IllegalArgumentException(
                                "jjq: field '" + field.wireName() + "' of " + name
                                        + " has map value kind " + vk);
                    }
                }
                case OPTIONAL -> {
                    if (BindingSchema.optionalInnerType(field) == null) {
                        throw new IllegalArgumentException("jjq: field '" + field.wireName()
                                + "' of " + name + " has no single Optional type argument");
                    }
                }
                default -> throw new IllegalArgumentException("jjq: field '" + field.wireName()
                        + "' of " + name + " has kind " + field.kind());
            }
        }
        // Per-field POJO writes, resolved once up front so a drifted
        // schema fails generation before any bytecode is emitted.
        BindingSchema.PojoWrite[] pojoWrites = pojo
                ? new BindingSchema.PojoWrite[fields.size()]
                : null;
        Constructor<?> ctor;
        Class<?>[] ctorTypes = new Class<?>[pojo ? 0 : fields.size()];
        if (pojo) {
            try {
                ctor = type.getDeclaredConstructor();
            } catch (NoSuchMethodException e) {
                throw new IllegalArgumentException(
                        "jjq: no no-arg constructor for " + name, e);
            }
            for (int i = 0; i < fields.size(); i++) {
                BindingSchema.Field field = fields.get(i);
                pojoWrites[i] = BindingSchema.resolvePojoWrite(
                        type, field.javaName(), field.javaType(), schema.bindDocumentOrder());
                if (pojoWrites[i] == null) {
                    throw new IllegalArgumentException("jjq: field '" + field.wireName()
                            + "' of " + name + " has no package-visible setter or field");
                }
            }
        } else {
            for (BindingSchema.Field field : fields) {
                ctorTypes[field.constructorIndex()] = field.javaType();
            }
            try {
                ctor = type.getDeclaredConstructor(ctorTypes);
            } catch (NoSuchMethodException e) {
                throw new IllegalArgumentException(
                        "jjq: no canonical constructor for " + name, e);
            }
        }
        if (Modifier.isPrivate(ctor.getModifiers())) {
            throw new IllegalArgumentException(
                    "jjq: private " + (pojo ? "no-arg" : "canonical") + " constructor uses the reflective path: "
                            + name);
        }

        ClassDesc kindDesc = ClassDesc.of(JqValues.JqCursor.ValueKind.class.getName());
        // Dispatch key layout: primaries in field order first (keeping the
        // cursor's positional hint identical for primary-only documents),
        // then aliases in field/declaration order skipping keys an earlier
        // entry claimed — mirroring the tree path's name-to-field map,
        // where a primary put wins and aliases are putIfAbsent. keyToField
        // maps each key slot to its field; readers without aliases keep the
        // historical dispatch where the key index IS the field index.
        List<String> keyList = new ArrayList<>(fields.size());
        for (BindingSchema.Field field : fields) {
            keyList.add(field.wireName());
        }
        List<Integer> aliasField = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            for (String alias : fields.get(i).aliases()) {
                if (!keyList.contains(alias)) {
                    keyList.add(alias);
                    aliasField.add(i);
                }
            }
        }
        boolean hasAliases = !aliasField.isEmpty();
        int[] keyToField = new int[keyList.size()];
        for (int i = 0; i < fields.size(); i++) {
            keyToField[i] = i;
        }
        for (int j = 0; j < aliasField.size(); j++) {
            keyToField[fields.size() + j] = aliasField.get(j);
        }
        // Wide key sets dispatch through the cursor's slot table (the
        // linear scan's average compares outgrow one mixed-hash lookup).
        boolean keyTable = keyList.size() > KEY_TABLE_ABOVE_KEYS;
        // Nested eligible RECORD values delegate to a colocated reader
        // instance (stateless and thread-safe), constructed once with this
        // reader. The helper type is the record class whose reader a field
        // needs: the field itself (RECORD), a collection field's record
        // ELEMENT, an Optional field's record INNER, or an Optional
        // collection's record element. Names are deterministic, so the
        // processor guarantees the helper classes exist before this reader
        // loads.
        Map<BindingSchema.Field, String> nestedReaderNames = new LinkedHashMap<>();
        for (BindingSchema.Field field : fields) {
            Class<?> helperType = recordHelperTypeFor(field);
            if (helperType != null) {
                nestedReaderNames.put(field, readerNameFor.apply(helperType.getName()));
            }
        }
        boolean hasNested = !nestedReaderNames.isEmpty();
        // Wire-named enums referenced by this schema: a static lookup
        // helper is baked per enum type (wire names first in declaration
        // order, then constant names — the tree path's handler order).
        Map<Class<?>, Map<String, String>> enumWires = schema.enumWireNames();

        MethodDesc mStrictSlice = MethodDesc.of(JqValues.class, "strictCursor",
                JqValues.JqCursor.class, byte[].class, int.class, int.class);
        MethodDesc mBeginDoc = MethodDesc.of(JqValues.JqCursor.class, "beginDocument", boolean.class);
        MethodDesc mBeginObj = MethodDesc.of(JqValues.JqCursor.class, "beginObject", boolean.class);
        MethodDesc mNext = MethodDesc.of(JqValues.JqCursor.class, "nextField", boolean.class);
        MethodDesc mIndex = keyTable
                ? MethodDesc.of(JqValues.JqCursor.class, "fieldIndexTable", int.class,
                        byte[][].class, int[].class, int[].class)
                : MethodDesc.of(JqValues.JqCursor.class, "fieldIndexHashed", int.class,
                        byte[][].class, int[].class);
        MethodDesc mColon = MethodDesc.of(JqValues.JqCursor.class, "expectColon", boolean.class);
        MethodDesc mPeek = MethodDesc.of(JqValues.JqCursor.class, "peekValue",
                JqValues.JqCursor.ValueKind.class);
        MethodDesc mReadString = MethodDesc.of(JqValues.JqCursor.class, "readString", String.class);
        MethodDesc mReadLong = MethodDesc.of(JqValues.JqCursor.class, "readLong", boolean.class);
        MethodDesc mLongValue = MethodDesc.of(JqValues.JqCursor.class, "longValue", long.class);
        MethodDesc mReadInt = MethodDesc.of(JqValues.JqCursor.class, "readInt", boolean.class);
        MethodDesc mIntValue = MethodDesc.of(JqValues.JqCursor.class, "intValue", int.class);
        MethodDesc mReadBool = MethodDesc.of(JqValues.JqCursor.class, "readBoolean", boolean.class);
        MethodDesc mBoolValue = MethodDesc.of(JqValues.JqCursor.class, "booleanValue", boolean.class);
        MethodDesc mReadNull = MethodDesc.of(JqValues.JqCursor.class, "readNull", boolean.class);
        MethodDesc mSkipUnknown = MethodDesc.of(JqValues.JqCursor.class, "skipUnknownField", boolean.class);
        MethodDesc mFailOnUnknown = MethodDesc.of(JqMapper.class, "isFailOnUnknownProperties", boolean.class);
        MethodDesc mEnd = MethodDesc.of(JqValues.JqCursor.class, "endInput", boolean.class);
        Const cString = Const.of(EnumDesc.of(kindDesc, "STRING"));
        Const cNumber = Const.of(EnumDesc.of(kindDesc, "NUMBER"));
        Const cTrue = Const.of(EnumDesc.of(kindDesc, "TRUE"));
        Const cFalse = Const.of(EnumDesc.of(kindDesc, "FALSE"));
        Const cNull = Const.of(EnumDesc.of(kindDesc, "NULL"));

        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(readerNameFor.apply(name), cc -> {
            cc.implements_(DirectReader.class);
            // Dispatch table, built once per reader in the constructor:
            // readers are singletons, so per-request matching allocates
            // nothing beyond the decoded values themselves.
            FieldDesc keysDesc = cc.field("keys", fc -> fc.setType(byte[][].class));
            // Prefilter hashes, computed at build time with the same
            // function the cursor inlines while scanning (pinned by test).
            FieldDesc hashesDesc = cc.field("keyHashes", fc -> fc.setType(int[].class));
            // Present only for wide key sets: the open-addressing slot
            // table the cursor's table dispatch probes.
            FieldDesc keySlotsDesc = keyTable
                    ? cc.field("keySlots", fc -> fc.setType(int[].class)) : null;
            // Present only when aliases exist: key slot to field index.
            FieldDesc keyToFieldDesc = hasAliases
                    ? cc.field("keyToField", fc -> fc.setType(int[].class)) : null;
            Map<BindingSchema.Field, FieldDesc> nestedReaderFields = new LinkedHashMap<>();
            for (Map.Entry<BindingSchema.Field, String> nested : nestedReaderNames.entrySet()) {
                nestedReaderFields.put(nested.getKey(),
                        cc.field("f_" + nested.getKey().javaName(),
                                fc -> fc.setType(ClassDesc.of(nested.getValue()))));
            }
            // Zero-length typed templates for array-typed collection fields
            // (T[] targets) and Optional<T[]> inners: created once per
            // reader, shared per call — toArray only reads the length (and
            // returns the template itself for empty arrays), so sharing is
            // safe.
            Map<BindingSchema.Field, FieldDesc> arrayTemplateFields = new LinkedHashMap<>();
            for (BindingSchema.Field field : fields) {
                Class<?> component = arrayComponentFor(field);
                if (component != null) {
                    arrayTemplateFields.put(field,
                            cc.field("t_" + field.javaName(),
                                    fc -> fc.setType(arrayDescOf(component))));
                }
            }
            // Wire-name lookup helpers, one per referenced enum type (an
            // instance method: gizmo2 offers no static body creator, and
            // readers are stateless singletons). Byte-level matching
            // (issue #277): the helper hands the cursor to
            // JqCursor.indexEnumValue over baked spelling tables — no
            // per-field String allocation and no equals chain. Candidates
            // follow the tree path's handler order: wire names in
            // declaration order, then constant names no wire entry already
            // covers (the codegen twin's dedup — a constant whose name
            // appears as a wire value always resolves through the wire
            // match first, so its constant-name check was dead). No match
            // (unknown, escaped, or malformed) returns null and the caller
            // falls back so the tree path reports the error with its
            // attribution.
            Map<Class<?>, MethodDesc> wireEnumHelpers = new LinkedHashMap<>();
            Map<Class<?>, List<String>> wireSpellings = new LinkedHashMap<>();
            Map<Class<?>, FieldDesc> wireKeyFields = new LinkedHashMap<>();
            Map<Class<?>, FieldDesc> wireHashFields = new LinkedHashMap<>();
            Set<String> helperNames = new LinkedHashSet<>();
            for (Map.Entry<Class<?>, Map<String, String>> wire : enumWires.entrySet()) {
                Class<?> enumType = wire.getKey();
                List<String> spellings = new ArrayList<>();
                List<String> constants = new ArrayList<>();
                // Every wire spelling counts for precedence even when
                // skipped below: a non-clean spelling must still suppress
                // the constant-name check for the same text (wire wins),
                // and duplicate @JqName spellings dedupe here.
                Set<String> wireTexts = new LinkedHashSet<>(wire.getValue().values());
                for (Map.Entry<String, String> entry : wire.getValue().entrySet()) {
                    String spelling = entry.getValue();
                    // Clean-UTF-8 gate (issue #277 review): the cursor's
                    // byte scan stops only at the closing quote and a
                    // backslash — it does not reject unescaped control
                    // characters, and an unpaired surrogate encodes to
                    // '?' (0x3F) under getBytes(UTF_8), which a literal
                    // question-mark token would false-match. A spelling
                    // that cannot appear as clean raw bytes in valid JSON
                    // stays off the table: its (escaped) spellings fall
                    // back and the tree path decodes and binds them
                    // exactly.
                    if (JqValues.cleanUtf8Key(spelling) == null) {
                        continue;
                    }
                    spellings.add(spelling);
                    constants.add(entry.getKey());
                }
                for (Object constant : enumType.getEnumConstants()) {
                    String constantName = ((Enum<?>) constant).name();
                    if (!wireTexts.contains(constantName)
                            && JqValues.cleanUtf8Key(constantName) != null) {
                        spellings.add(constantName);
                        constants.add(constantName);
                    }
                }
                wireSpellings.put(enumType, spellings);
                String methodName = "wire$" + enumType.getSimpleName().replace('$', '_');
                while (!helperNames.add(methodName)) {
                    methodName = methodName + "$";
                }
                FieldDesc enumKeysDesc = cc.field(methodName + "$keys",
                        fc -> fc.setType(byte[][].class));
                FieldDesc enumHashesDesc = cc.field(methodName + "$hashes",
                        fc -> fc.setType(int[].class));
                wireKeyFields.put(enumType, enumKeysDesc);
                wireHashFields.put(enumType, enumHashesDesc);
                MethodDesc md = cc.method(methodName,
                        MethodTypeDesc.of(returnDescOf(enumType),
                                ClassDesc.of(JqValues.JqCursor.class.getName())),
                        mc -> {
                            var cursorParam = mc.parameter("cursor", JqValues.JqCursor.class);
                            mc.body(bc -> {
                                LocalVar idx = bc.localVar("idx", bc.invokeVirtual(
                                        M_INDEX_ENUM_VALUE, cursorParam,
                                        bc.get(mc.this_().field(enumKeysDesc)),
                                        bc.get(mc.this_().field(enumHashesDesc))));
                                bc.switch_(idx, sc -> {
                                    for (int i = 0; i < constants.size(); i++) {
                                        String constant = constants.get(i);
                                        sc.caseOf(i, b -> b.return_(b.getStaticField(
                                                FieldDesc.of(enumType, constant))));
                                    }
                                    sc.default_(b -> b.return_(Const.ofNull(enumType)));
                                });
                            });
                        });
                wireEnumHelpers.put(enumType, md);
            }
            cc.constructor(mc -> mc.body(bc -> {
                bc.invokeSpecial(ConstructorDesc.of(Object.class), mc.this_());
                List<Expr> keyExprs = new ArrayList<>(keyList.size());
                List<Expr> hashExprs = new ArrayList<>(keyList.size());
                for (String key : keyList) {
                    byte[] wire = key.getBytes(StandardCharsets.UTF_8);
                    keyExprs.add(bc.invokeVirtual(
                            MethodDesc.of(String.class, "getBytes", byte[].class, Charset.class),
                            Const.of(key),
                            bc.getStaticField(FieldDesc.of(StandardCharsets.class, "UTF_8"))));
                    hashExprs.add(Const.of(JqValues.hashFieldName(wire, 0, wire.length)));
                }
                bc.set(mc.this_().field(keysDesc),
                        bc.newArray(ClassDesc.ofDescriptor("[B"), keyExprs));
                bc.set(mc.this_().field(hashesDesc),
                        bc.newArray(ClassDesc.ofDescriptor("I"), hashExprs));
                if (hasAliases) {
                    List<Expr> mapExprs = new ArrayList<>(keyToField.length);
                    for (int fieldIndex : keyToField) {
                        mapExprs.add(Const.of(fieldIndex));
                    }
                    bc.set(mc.this_().field(keyToFieldDesc),
                            bc.newArray(ClassDesc.ofDescriptor("I"), mapExprs));
                }
                if (keyTable) {
                    bc.set(mc.this_().field(keySlotsDesc), bc.invokeStatic(
                            MethodDesc.of(JqValues.class, "buildKeySlots",
                                    int[].class, byte[][].class, int[].class),
                            List.of(mc.this_().field(keysDesc),
                                    mc.this_().field(hashesDesc))));
                }
                // Wire-enum spelling tables (issue #277): UTF-8 bytes and
                // precomputed hashes of each candidate, the same shape the
                // cursor's value classifier probes.
                for (Map.Entry<Class<?>, List<String>> enumEntry : wireSpellings.entrySet()) {
                    List<Expr> wireKeyExprs = new ArrayList<>();
                    List<Expr> wireHashExprs = new ArrayList<>();
                    for (String spelling : enumEntry.getValue()) {
                        byte[] spellingBytes = spelling.getBytes(StandardCharsets.UTF_8);
                        wireKeyExprs.add(bc.invokeVirtual(
                                MethodDesc.of(String.class, "getBytes", byte[].class, Charset.class),
                                Const.of(spelling),
                                bc.getStaticField(FieldDesc.of(StandardCharsets.class, "UTF_8"))));
                        wireHashExprs.add(Const.of(JqValues.hashFieldName(
                                spellingBytes, 0, spellingBytes.length)));
                    }
                    bc.set(mc.this_().field(wireKeyFields.get(enumEntry.getKey())),
                            bc.newArray(ClassDesc.ofDescriptor("[B"), wireKeyExprs));
                    bc.set(mc.this_().field(wireHashFields.get(enumEntry.getKey())),
                            bc.newArray(ClassDesc.ofDescriptor("I"), wireHashExprs));
                }
                for (Map.Entry<BindingSchema.Field, FieldDesc> nested : nestedReaderFields.entrySet()) {
                    bc.set(mc.this_().field(nested.getValue()), bc.new_(ConstructorDesc.of(
                            ClassDesc.of(nestedReaderNames.get(nested.getKey())))));
                }
                for (Map.Entry<BindingSchema.Field, FieldDesc> template : arrayTemplateFields.entrySet()) {
                    Class<?> component = arrayComponentFor(template.getKey());
                    bc.set(mc.this_().field(template.getValue()), bc.cast(
                            bc.invokeStatic(M_ARRAY_NEW_INSTANCE,
                                    List.of(Const.of(component), Const.of(0))),
                            arrayDescOf(component)));
                }
                bc.return_();
            }));
            cc.method("type", mc -> {
                mc.returning(Class.class);
                mc.body(bc -> bc.return_(Const.of(type)));
            });
            boolean grouped = fields.size() > GROUPED_ABOVE_FIELDS;
            List<MethodDesc> fieldReaders = new ArrayList<>(fields.size());
            if (grouped) {
                for (int i = 0; i < fields.size(); i++) {
                    BindingSchema.Field field = fields.get(i);
                    // The mapper parameter exists only when nested fields
                    // need it, so grouped readers without nested fields keep
                    // their exact historical arity. Every variant receives
                    // the dispatch site's peeked shape (issue #274): the
                    // colon check and shape classification are hoisted at
                    // the call site, so no readF method re-emits them.
                    MethodTypeDesc signature = hasNested
                            ? MethodTypeDesc.of(returnDescOf(field.javaType()),
                                    ClassDesc.of(JqValues.JqCursor.class.getName()),
                                    kindDesc,
                                    ClassDesc.of(JqMapper.class.getName()))
                            : MethodTypeDesc.of(returnDescOf(field.javaType()),
                                    ClassDesc.of(JqValues.JqCursor.class.getName()),
                                    kindDesc);
                    MethodDesc md = cc.method("readF" + i, signature, mc -> {
                        var cur = mc.parameter("cursor", JqValues.JqCursor.class);
                        var pk = mc.parameter("peek", JqValues.JqCursor.ValueKind.class);
                        var map = hasNested ? mc.parameter("mapper", JqMapper.class) : null;
                        mc.body(bc -> {
                            // The dispatch site hoisted the colon check and
                            // shape peek (issue #274); cur and pk are used
                            // directly — emitTypedRead and emitElementDecode
                            // only read the peek, so no local slot copies.
                            LocalVar value = newValueLocal(bc, field);
                            bc.ifElse(bc.eq(pk, cNull),
                                    t -> ifNotFallback(t, t.invokeVirtual(mReadNull, cur)),
                                    e -> emitTypedRead(e, field, cur, value, pk,
                                            mc.this_(), map, nestedReaderFields,
                                            arrayTemplateFields, wireEnumHelpers,
                                            cNull, mPeek, mReadNull,
                                            cString, cNumber, cTrue, cFalse,
                                            mReadString, mReadLong, mLongValue, mReadInt,
                                            mIntValue, mReadBool, mBoolValue));
                            bc.return_(value);
                        });
                    });
                    fieldReaders.add(md);
                }
            }
            boolean docOrder = pojo && schema.bindDocumentOrder();
            boolean docPackInLong = docOrder && fields.size() <= 16;
            // Shared emission: the field loop and the required/construct
            // tail are emitted into read() — with the document-level
            // endInput check between them, exactly the historical order —
            // and into readAt() (list elements: loop then tail, no
            // endInput, which is document-scoped and belongs to the list
            // reader's outer frame).
            FieldLoopEmitter emitFieldLoop = (bc, cursor, self, mapper, wrapNestedFailure) -> {
                // Typed locals start at their mapping defaults (JVM
                // defaults): absent fields and explicit nulls both bind
                // these, exactly like the tree-based mapping.
                List<LocalVar> values = new ArrayList<>(fields.size());
                for (BindingSchema.Field field : fields) {
                    values.add(newValueLocal(bc, field));
                }
                // Presence/duplicate tracking as one bitmask for both shapes
                // (long covers the >32-field grouped readers; narrow readers
                // used to carry one boolean local per field).
                LocalVar seenBits = bc.localVar("seenBits", 0L);
                LocalVar docPacked = docPackInLong ? bc.localVar("docPacked", 0L) : null;
                LocalVar docShift = docPackInLong ? bc.localVar("docShift", 0) : null;
                LocalVar docArr = (docOrder && !docPackInLong)
                        ? bc.localVar("docArr", bc.newEmptyArray(byte.class, Const.of(fields.size())))
                        : null;
                LocalVar docCount = docOrder ? bc.localVar("docCount", 0) : null;
                java.util.function.Consumer<BlockCreator> emitWhile = loopBc -> {
                    loopBc.while_(cond -> cond.yield(cond.invokeVirtual(mNext, cursor)), body -> {
                        LocalVar key = body.localVar("k", keyTable
                                ? body.invokeVirtual(mIndex, cursor,
                                        body.get(self.field(keysDesc)),
                                        body.get(self.field(hashesDesc)),
                                        body.get(self.field(keySlotsDesc)))
                                : body.invokeVirtual(mIndex, cursor,
                                        body.get(self.field(keysDesc)),
                                        body.get(self.field(hashesDesc))));
                        body.ifElse(body.lt(key, 0), t -> {
                            t.if_(t.ne(key, Const.of(JqValues.JqCursor.UNKNOWN_FIELD)),
                                    f -> f.throw_(f.getStaticField(FALLBACK_INSTANCE)));
                            t.if_(t.isNotNull(mapper), nn -> nn.if_(
                                    nn.invokeVirtual(mFailOnUnknown, mapper),
                                    f -> f.throw_(f.getStaticField(FALLBACK_INSTANCE))));
                            ifNotFallback(t, t.invokeVirtual(mSkipUnknown, cursor));
                        }, e -> {
                            // Aliased readers map the matched key slot to its
                            // field; the duplicate check and dispatch switch on the
                            // FIELD, so a primary-plus-alias double spelling of one
                            // field falls back (the tree path's last-wins is not
                            // expressible as presence bits) while alias-only
                            // documents bind directly. Readers without aliases keep
                            // key == field index, byte-identical to the historical
                            // dispatch.
                            LocalVar slot = hasAliases
                                    ? e.localVar("fk", e.get(self.field(keyToFieldDesc)).elem(key))
                                    : key;
                            LocalVar bit = e.localVar("bit", e.shl(Const.of(1L), slot));
                            e.if_(e.ne(e.and(seenBits, bit), Const.of(0L)),
                                    t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                            e.set(seenBits, e.or(seenBits, bit));
                            if (docPackInLong) {
                                e.set(docPacked, e.or(docPacked, e.shl(e.cast(slot, long.class), docShift)));
                                e.set(docShift, e.add(docShift, Const.of(4)));
                                e.set(docCount, e.add(docCount, Const.of(1)));
                            } else if (docOrder) {
                                e.set(docArr.elem(docCount), e.cast(slot, byte.class));
                                e.set(docCount, e.add(docCount, Const.of(1)));
                            }
                            // Hoisted once per matched field, matching
                            // DirectReaderCodeGenerator (issue #274): the
                            // colon check and shape classification run
                            // before the dispatch, so no switch arm
                            // (non-grouped) or readF method (grouped)
                            // re-emits them — read() and readAt() each
                            // shrink by one colon+peek pair per field.
                            ifNotFallback(e, e.invokeVirtual(mColon, cursor));
                            LocalVar peek = e.localVar("pk", e.invokeVirtual(mPeek, cursor));
                            e.switch_(slot, sc -> {
                                for (int i = 0; i < fields.size(); i++) {
                                    if (grouped) {
                                        int fi = i;
                                        sc.caseOf(i, b -> {
                                            b.set(values.get(fi), hasNested
                                                    ? b.invokeVirtual(fieldReaders.get(fi), self, cursor, peek, mapper)
                                                    : b.invokeVirtual(fieldReaders.get(fi), self, cursor, peek));
                                        });
                                    } else {
                                        emitFieldCase(sc, i, fields.get(i), cursor, values.get(i), peek,
                                                self, mapper, nestedReaderFields, arrayTemplateFields,
                                                wireEnumHelpers,
                                                cNull, mPeek,
                                                cString, cNumber, cTrue, cFalse,
                                                mReadString, mReadLong, mLongValue, mReadInt,
                                                mIntValue, mReadBool, mBoolValue, mReadNull);
                                    }
                                }
                                sc.default_(b -> b.throw_(b.getStaticField(FALLBACK_INSTANCE)));
                            });
                        });
                    });
                };
                if (wrapNestedFailure) {
                    bc.try_(tc -> {
                        tc.body(emitWhile);
                        tc.catch_(JqMapperException.class, "e", (b2, ex) -> b2.throw_(
                                b2.invokeStatic(M_DR_USER_FAILURE, List.of(ex))));
                    });
                } else {
                    emitWhile.accept(bc);
                }
                return new ReaderLoopState(values, seenBits, docPacked, docArr, docCount);
            };
            java.util.function.BiConsumer<ReaderLoopState, io.quarkus.gizmo2.creator.BlockCreator> emitTail =
                    (state, bc) -> {
                        List<LocalVar> values = state.values();
                        LocalVar seenBits = state.seenBits();
                        // Required check runs only after the whole input passed
                        // strict validation, preserving syntax-before-binding
                        // failure precedence; declaration order matches
                        // TypeConverter.checkRequired exactly.
                        for (String wire : schema.required()) {
                            long mask = 1L << indexOfWire(fields, wire);
                            bc.if_(bc.eq(bc.and(seenBits, Const.of(mask)), Const.of(0L)),
                                    b -> emitMissingRequired(b, wire, type.getSimpleName()));
                        }
                        // The user construction code runs last: never before
                        // complete validation, never retried on fallback.
                        if (pojo) {
                            // No-arg constructor, then one write per PRESENT
                            // field (in JSON document order for JSON-B parity
                            // when docOrder is set, else schema order). Absent
                            // keys skip the write so POJO field initializers
                            // survive; explicit null counts as present and
                            // overwrites.
                            LocalVar obj = bc.localVar("pojo", Const.ofNull(type));
                            bc.try_(tc -> {
                                tc.body(b -> b.set(obj, b.new_(ConstructorDesc.of(type))));
                                tc.catch_(Exception.class, "e", (b2, ex) -> b2.throw_(
                                        b2.invokeStatic(M_DR_CONSTRUCT_FAILED,
                                                List.of(Const.of(type), b2.cast(ex, Throwable.class)))));
                            });
                            if (docPackInLong) {
                                LocalVar rem = bc.localVar("rem", state.docPacked());
                                LocalVar cnt = bc.localVar("cnt", state.docCount());
                                bc.while_(cond -> cond.yield(cond.gt(cnt, Const.of(0))), body -> {
                                    LocalVar fi = body.localVar("fi",
                                            body.cast(body.and(rem, Const.of(0xFL)), int.class));
                                    body.set(rem, body.ushr(rem, Const.of(4)));
                                    body.set(cnt, body.sub(cnt, Const.of(1)));
                                    body.switch_(fi, sc -> {
                                        for (int i = 0; i < fields.size(); i++) {
                                            int idx = i;
                                            sc.caseOf(idx, b -> emitPojoFieldWrite(b, obj, idx,
                                                    pojoWrites[idx], values, fields, type));
                                        }
                                    });
                                });
                            } else if (docOrder) {
                                LocalVar di = bc.localVar("di", 0);
                                LocalVar dc = state.docCount();
                                LocalVar da = state.docArr();
                                bc.while_(cond -> cond.yield(cond.lt(di, dc)), body -> {
                                    LocalVar fi = body.localVar("fi", body.cast(da.elem(di), int.class));
                                    body.set(di, body.add(di, Const.of(1)));
                                    body.switch_(fi, sc -> {
                                        for (int i = 0; i < fields.size(); i++) {
                                            int idx = i;
                                            sc.caseOf(idx, b -> emitPojoFieldWrite(b, obj, idx,
                                                    pojoWrites[idx], values, fields, type));
                                        }
                                    });
                                });
                            } else {
                                for (int i = 0; i < fields.size(); i++) {
                                    final int fi = i;
                                    final BindingSchema.PojoWrite write = pojoWrites[i];
                                    long present = 1L << i;
                                    bc.if_(bc.ne(bc.and(seenBits, Const.of(present)), Const.of(0L)),
                                            t -> emitPojoFieldWrite(t, obj, fi, write, values, fields, type));
                                }
                            }
                            bc.return_(obj);
                        } else {
                            List<Expr> args = new ArrayList<>(fields.size());
                            List<BindingSchema.Field> byCtor = new ArrayList<>(fields);
                            byCtor.sort(java.util.Comparator.comparingInt(BindingSchema.Field::constructorIndex));
                            for (BindingSchema.Field field : byCtor) {
                                args.add(values.get(fields.indexOf(field)));
                            }
                            bc.try_(tc -> {
                                tc.body(b -> b.return_(b.new_(
                                        ConstructorDesc.of(type, ctorTypes), args)));
                                tc.catch_(Exception.class, "e", (b2, ex) -> b2.throw_(
                                        b2.invokeStatic(M_DR_CONSTRUCT_FAILED,
                                                List.of(Const.of(type), b2.cast(ex, Throwable.class)))));
                            });
                        }
                    };
            cc.method("read", mc -> {
                // Erased signature (Object, not T): the JVM resolves
                // interface dispatch by exact descriptor, so a covariant
                // return here would need a synthetic bridge method (same
                // rule as the generated enum bindings).
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                // Nested fields consult the mapper indirectly through their
                // reader; flat readers ignore it (everything is baked at
                // build time).
                var mapperParam = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeInterface(
                        MethodDesc.of(DirectReader.class, "read", Object.class,
                                byte[].class, int.class, int.class, JqMapper.class),
                        mc.this_(), List.of(json, Const.of(0),
                                json.length(), mapperParam))));
            });
            cc.method("read", mc -> {
                // Slice variant (issue #270): identical framing over
                // json[offset, offset + length) — zero-copy decoding of
                // borrowed buffers, with the end-of-input check still
                // ahead of every required check and constructor (#260).
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                var offset = mc.parameter("offset", int.class);
                var length = mc.parameter("length", int.class);
                var mapperParam = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar cursor = bc.localVar("cursor",
                            bc.invokeStatic(mStrictSlice, List.of(json, offset, length)));
                    ifNotFallback(bc, bc.invokeVirtual(mBeginDoc, cursor));
                    ifNotFallback(bc, bc.invokeVirtual(mBeginObj, cursor));
                    ReaderLoopState state = emitFieldLoop.emit(bc, cursor, mc.this_(), mapperParam, hasNested);
                    ifNotFallback(bc, bc.invokeVirtual(mEnd, cursor));
                    emitTail.accept(state, bc);
                });
            });
            cc.method("readAt", mc -> {
                // One object at the cursor's current position — the entry
                // generated list readers drive per element. Same field
                // loop, required checks and construction as read(), minus
                // the document framing (beginDocument/endInput belong to
                // the caller). The bridge on DirectReader converts any
                // non-user element failure into a fallback while propagating
                // user constructor/setter failures with their enclosing path.
                mc.returning(Object.class);
                var cursorParam = mc.parameter("cursor", JqValues.JqCursor.class);
                var mapperParam = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> {
                    LocalVar cursor = bc.localVar("cursor", cursorParam);
                    ifNotFallback(bc, bc.invokeVirtual(mBeginObj, cursor));
                    ReaderLoopState state = emitFieldLoop.emit(bc, cursor, mc.this_(), mapperParam, false);
                    emitTail.accept(state, bc);
                });
            });
        });
    }

    private static void emitPojoFieldWrite(BlockCreator t, LocalVar obj, int fi,
            BindingSchema.PojoWrite write, List<LocalVar> values,
            List<BindingSchema.Field> fields, Class<?> type) {
        if (write.setter() != null) {
            t.try_(tc -> {
                tc.body(b -> b.invokeVirtual(MethodDesc.of(write.setter()), obj, values.get(fi)));
                tc.catch_(Exception.class, "e", (b2, ex) -> b2.throw_(
                        b2.invokeStatic(M_DR_WRITE_FAILED,
                                List.of(Const.of(fields.get(fi).javaName()),
                                        Const.of(type),
                                        b2.cast(ex, Throwable.class)))));
            });
        } else {
            t.set(obj.field(FieldDesc.of(write.field())), values.get(fi));
        }
    }

    /** Locals crossing from the field loop to the required/construct tail. */
    private record ReaderLoopState(List<LocalVar> values, LocalVar seenBits,
            LocalVar docPacked, LocalVar docArr, LocalVar docCount) {}

    /** Emits the field loop for a block, cursor, self and mapper reference. */
    @FunctionalInterface
    private interface FieldLoopEmitter {
        ReaderLoopState emit(io.quarkus.gizmo2.creator.BlockCreator bc, LocalVar cursor,
                Expr self, Expr mapper, boolean wrapNestedFailure);
    }

    /** Generated reader class name for top-level {@code List<elementType>} documents. */
    public static String directListReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_ListDirectReader";
    }

    /**
     * Emit a direct byte-to-{@code List<elementType>} reader that drives the
     * element's generated reader per array element: strict cursor over the
     * bytes, one beginArray, then nextElement/readAt per element with any
     * element failure converted to a whole-list fallback (the tree path
     * then reports indexed binding errors and syntax-first precedence),
     * and endInput after the closing bracket.
     *
     * @param output              where the generated class bytes go
     * @param elementType         the eligible element class (reader generated)
     * @param elementReaderBinary the element reader's generated class name
     */
    public static void generateDirectListReader(ClassOutput output, Class<?> elementType,
            String elementReaderBinary) {
        generateDirectListReader(output, elementType, elementReaderBinary,
                directListReaderClassNameFor(elementType.getName()));
    }

    /**
     * Emit a direct byte-to-{@code List<elementType>} reader under an explicit
     * generated class name.
     *
     * @param output              where the generated class bytes go
     * @param elementType         the eligible element class (reader generated)
     * @param elementReaderBinary the element reader's generated class name
     * @param targetClassName     the generated list-reader class name
     */
    public static void generateDirectListReader(ClassOutput output, Class<?> elementType,
            String elementReaderBinary, String targetClassName) {
        ClassDesc elementReaderDesc = ClassDesc.of(elementReaderBinary);
        MethodDesc mReadList = MethodDesc.of(DirectReader.class, "readList",
                java.util.List.class, byte[].class, DirectReader.class, JqMapper.class);
        MethodDesc mReadListSlice = MethodDesc.of(DirectReader.class, "readList",
                java.util.List.class, byte[].class, int.class, int.class, DirectReader.class, JqMapper.class);

        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(targetClassName, cc -> {
            cc.implements_(DirectReader.class);
            // The element reader is stateless and thread-safe: one shared
            // instance, constructed once with this list reader.
            FieldDesc elementDesc = cc.field("element", fc -> fc.setType(elementReaderDesc));
            cc.constructor(mc -> mc.body(bc -> {
                bc.invokeSpecial(ConstructorDesc.of(Object.class), mc.this_());
                bc.set(mc.this_().field(elementDesc), bc.new_(ConstructorDesc.of(elementReaderDesc)));
                bc.return_();
            }));
            cc.method("type", mc -> {
                mc.returning(Class.class);
                mc.body(bc -> bc.return_(Const.of(java.util.List.class)));
            });
            cc.method("read", mc -> {
                // Erased signature, same rule as the element reader's read.
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(mReadList,
                        List.of(json, mc.this_().field(elementDesc), mapper))));
            });
            cc.method("read", mc -> {
                // Slice variant (issue #270): decode json[offset, offset +
                // length) without copying (borrowed buffers are safe —
                // elements materialize every value).
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                var offset = mc.parameter("offset", int.class);
                var length = mc.parameter("length", int.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(mReadListSlice,
                        List.of(json, offset, length, mc.this_().field(elementDesc), mapper))));
            });
        });
    }

    /** Generated reader class name for top-level {@code elementType[]} documents. */
    public static String directArrayReaderClassNameFor(String className) {
        int dot = className.lastIndexOf('.');
        String pkg = dot < 0 ? "" : className.substring(0, dot + 1);
        String binary = dot < 0 ? className : className.substring(dot + 1);
        return pkg + binary.replace('$', '_') + "_ArrayDirectReader";
    }

    /**
     * Emit a direct byte-to-{@code elementType[]} reader that drives the
     * element's generated reader per array element, mirroring the list
     * reader: strict cursor, one beginArray, nextElement/readAt per
     * element with any element failure converted to a whole-array
     * fallback, endInput after the closing bracket, then a typed
     * {@code toArray} on a cached zero-length template (created once per
     * reader; {@code toArray} only reads its length and returns it
     * unchanged for empty documents, so sharing is safe).
     *
     * @param output              where the generated class bytes go
     * @param elementType         the eligible element class (reader generated)
     * @param elementReaderBinary the element reader's generated class name
     */
    public static void generateDirectArrayReader(ClassOutput output, Class<?> elementType,
            String elementReaderBinary) {
        generateDirectArrayReader(output, elementType, elementReaderBinary,
                directArrayReaderClassNameFor(elementType.getName()));
    }

    /**
     * Emit a direct byte-to-{@code elementType[]} reader under an explicit
     * generated class name.
     *
     * @param output              where the generated class bytes go
     * @param elementType         the eligible element class (reader generated)
     * @param elementReaderBinary the element reader's generated class name
     * @param targetClassName     the generated array-reader class name
     */
    public static void generateDirectArrayReader(ClassOutput output, Class<?> elementType,
            String elementReaderBinary, String targetClassName) {
        ClassDesc elementReaderDesc = ClassDesc.of(elementReaderBinary);
        ClassDesc arrayDesc = ClassDesc.ofDescriptor(
                "[L" + elementType.getName().replace('.', '/') + ";");
        MethodDesc mReadArray = MethodDesc.of(DirectReader.class, "readArray",
                Object[].class, byte[].class, Object[].class, DirectReader.class, JqMapper.class);
        MethodDesc mReadArraySlice = MethodDesc.of(DirectReader.class, "readArray",
                Object[].class, byte[].class, int.class, int.class, Object[].class, DirectReader.class, JqMapper.class);
        MethodDesc mNewInstance = MethodDesc.of(java.lang.reflect.Array.class, "newInstance",
                Object.class, Class.class, int.class);

        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(targetClassName, cc -> {
            cc.implements_(DirectReader.class);
            // The element reader is stateless and thread-safe: one shared
            // instance, constructed once with this array reader.
            FieldDesc elementDesc = cc.field("element", fc -> fc.setType(elementReaderDesc));
            FieldDesc templateDesc = cc.field("template", fc -> fc.setType(arrayDesc));
            cc.constructor(mc -> mc.body(bc -> {
                bc.invokeSpecial(ConstructorDesc.of(Object.class), mc.this_());
                bc.set(mc.this_().field(elementDesc), bc.new_(ConstructorDesc.of(elementReaderDesc)));
                bc.set(mc.this_().field(templateDesc), bc.cast(
                        bc.invokeStatic(mNewInstance, List.of(Const.of(elementType), Const.of(0))),
                        arrayDesc));
                bc.return_();
            }));
            cc.method("type", mc -> {
                mc.returning(Class.class);
                mc.body(bc -> bc.return_(Const.of(elementType.arrayType())));
            });
            cc.method("read", mc -> {
                // Erased signature, same rule as the element reader's read.
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(mReadArray,
                        List.of(json, mc.this_().field(templateDesc),
                                mc.this_().field(elementDesc), mapper))));
            });
            cc.method("read", mc -> {
                // Slice variant (issue #270): decode json[offset, offset +
                // length) without copying, then the typed toArray.
                mc.returning(Object.class);
                var json = mc.parameter("json", byte[].class);
                var offset = mc.parameter("offset", int.class);
                var length = mc.parameter("length", int.class);
                var mapper = mc.parameter("mapper", JqMapper.class);
                mc.body(bc -> bc.return_(bc.invokeStatic(mReadArraySlice,
                        List.of(json, offset, length, mc.this_().field(templateDesc),
                                mc.this_().field(elementDesc), mapper))));
            });
        });
    }

    /** Index of a wire name in schema order (required names always resolve). */
    private static int indexOfWire(List<BindingSchema.Field> fields, String wire) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).wireName().equals(wire)) return i;
        }
        throw new IllegalStateException("jjq: required wire '" + wire + "' is not a field");
    }

    /** ClassDesc for a field type, primitives included (helper return types). */
    private static ClassDesc returnDescOf(Class<?> type) {
        if (type == int.class) return ClassDesc.ofDescriptor("I");
        if (type == long.class) return ClassDesc.ofDescriptor("J");
        if (type == boolean.class) return ClassDesc.ofDescriptor("Z");
        return ClassDesc.of(type.getName());
    }

    /** Reference-array descriptor for a component class ({@code [Lpkg/Cls;}). */
    private static ClassDesc arrayDescOf(Class<?> component) {
        return ClassDesc.ofDescriptor("[L" + component.getName().replace('.', '/') + ";");
    }

    /** Raw class of a reflective type (mirrors TypeConverter.rawClass). */
    private static Class<?> rawClassOf(java.lang.reflect.Type type) {
        if (type instanceof Class<?> c) return c;
        if (type instanceof java.lang.reflect.ParameterizedType pt) {
            return (Class<?>) pt.getRawType();
        }
        return Object.class;
    }

    /**
     * The record class whose colocated reader a field needs, or null:
     * RECORD fields need their own type's reader; collection fields with
     * record elements need the ELEMENT reader; Optional fields need the
     * reader of their record INNER (directly, or as a collection element).
     */
    static Class<?> recordHelperTypeFor(BindingSchema.Field field) {
        switch (field.kind()) {
            case RECORD:
                return field.javaType();
            case LIST, SET, ARRAY: {
                Class<?> element = BindingSchema.collectionElementClass(field);
                return element != null
                        && TypeConverter.resolveKind(element, element) == TypeConverter.Kind.RECORD
                        ? element : null;
            }
            case MAP: {
                Class<?> val = BindingSchema.mapValueClass(field);
                return val != null
                        && TypeConverter.resolveKind(val, val) == TypeConverter.Kind.RECORD
                        ? val : null;
            }
            case OPTIONAL: {
                java.lang.reflect.Type inner = BindingSchema.optionalInnerType(field);
                if (inner == null) return null;
                Class<?> innerClass = rawClassOf(inner);
                TypeConverter.Kind innerKind = TypeConverter.resolveKind(innerClass, inner);
                if (innerKind == TypeConverter.Kind.RECORD) return innerClass;
                if (innerKind == TypeConverter.Kind.LIST || innerKind == TypeConverter.Kind.SET
                        || innerKind == TypeConverter.Kind.ARRAY) {
                    Class<?> element = BindingSchema.collectionElementClass(
                            innerKind, innerClass, inner);
                    return element != null
                            && TypeConverter.resolveKind(element, element) == TypeConverter.Kind.RECORD
                            ? element : null;
                }
                if (innerKind == TypeConverter.Kind.MAP) {
                    Class<?> val = BindingSchema.mapValueClass(innerKind, innerClass, inner);
                    return val != null
                            && TypeConverter.resolveKind(val, val) == TypeConverter.Kind.RECORD
                            ? val : null;
                }
                return null;
            }
            default:
                return null;
        }
    }

    /**
     * The reference-array component a field's typed template needs, or
     * null: ARRAY fields use their own component; {@code Optional<T[]>}
     * fields use the inner array's component.
     */
    static Class<?> arrayComponentFor(BindingSchema.Field field) {
        if (field.kind() == TypeConverter.Kind.ARRAY) {
            Class<?> component = field.javaType().getComponentType();
            return component != null && !component.isPrimitive() && !component.isArray()
                    ? component : null;
        }
        if (field.kind() == TypeConverter.Kind.OPTIONAL) {
            java.lang.reflect.Type inner = BindingSchema.optionalInnerType(field);
            if (inner instanceof Class<?> innerClass && innerClass.isArray()) {
                Class<?> component = innerClass.getComponentType();
                return component != null && !component.isPrimitive() && !component.isArray()
                        ? component : null;
            }
        }
        return null;
    }

    /** Required-field failure, identical for both reader shapes. */
    private static void emitMissingRequired(io.quarkus.gizmo2.creator.BlockCreator b,
            String wire, String simpleName) {
        b.throw_(b.invokeVirtual(
                MethodDesc.of(JqMapperException.class, "prependPath",
                        JqMapperException.class, String.class),
                b.new_(JqMapperException.class, List.of(Const.of(
                        "Missing required field \"" + wire + "\" for " + simpleName))),
                Const.of(wire)));
    }

    /** Value local for one field, initialized to its mapping default. */
    private static LocalVar newValueLocal(BlockCreator bc, BindingSchema.Field field) {
        String name = "f_" + field.javaName();
        Class<?> javaType = field.javaType();
        if (javaType == String.class) {
            return bc.localVar(name, String.class, Const.ofNull(String.class));
        }
        if (javaType == int.class) return bc.localVar(name, 0);
        if (javaType == long.class) return bc.localVar(name, 0L);
        if (javaType == boolean.class) return bc.localVar(name, false);
        if (javaType == double.class) return bc.localVar(name, 0.0);
        if (javaType == float.class) return bc.localVar(name, 0.0f);
        if (javaType == short.class) return bc.localVar(name, (short) 0);
        if (javaType == byte.class) return bc.localVar(name, (byte) 0);
        if (javaType == char.class) return bc.localVar(name, '\0');
        // Optional fields bind Optional.empty() when absent or explicitly
        // null — the tree path's null mapping — and Optional.of(v) when
        // present.
        if (field.kind() == TypeConverter.Kind.OPTIONAL) {
            return bc.localVar(name, javaType, bc.invokeStatic(M_OPTIONAL_EMPTY));
        }
        // All other eligible non-primitive fields (boxed scalars, BigDecimal,
        // BigInteger, UUID, java.time.*, enums, nested records, collections,
        // maps, arrays) default to typed null.
        if (!javaType.isPrimitive()) {
            return bc.localVar(name, javaType, Const.ofNull(javaType));
        }
        throw new IllegalArgumentException(
                "jjq: field '" + field.wireName() + "' has unsupported type " + javaType.getName());
    }

    /** Emit one field case: null-or-typed read. The duplicate check, the
     *  colon check, and the shape peek are hoisted to the caller above the
     *  switch (issue #274); the case starts on the value with the peeked
     *  shape. */
    private static void emitFieldCase(io.quarkus.gizmo2.creator.SwitchCreator sc, int index,
            BindingSchema.Field field, LocalVar cursor, LocalVar value, LocalVar peek,
            Expr self, Expr mapper, Map<BindingSchema.Field, FieldDesc> nestedReaders,
            Map<BindingSchema.Field, FieldDesc> arrayTemplates,
            Map<Class<?>, MethodDesc> wireEnumHelpers,
            Const cNull, MethodDesc mPeek,
            Const cString, Const cNumber, Const cTrue, Const cFalse,
            MethodDesc mReadString, MethodDesc mReadLong, MethodDesc mLongValue,
            MethodDesc mReadInt, MethodDesc mIntValue, MethodDesc mReadBool, MethodDesc mBoolValue,
            MethodDesc mReadNull) {
        sc.caseOf(index, b -> {
            // The caller hoisted expectColon() + peekValue() before the
            // dispatch, so the cursor is on the value with its peeked shape
            // (issue #274). Explicit null counts as present and keeps the
            // mapping default.
            b.ifElse(b.eq(peek, cNull),
                    t -> ifNotFallback(t, t.invokeVirtual(mReadNull, cursor)),
                    e -> emitTypedRead(e, field, cursor, value, peek,
                            self, mapper, nestedReaders, arrayTemplates, wireEnumHelpers,
                            cNull, mPeek, mReadNull,
                            cString, cNumber, cTrue, cFalse,
                            mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                            mReadBool, mBoolValue));
        });
    }

    /** Emit the canonical typed read for one field (mismatch means fallback). */
    private static void emitTypedRead(BlockCreator e, BindingSchema.Field field,
            Expr cursor, LocalVar value, Expr peek,
            Expr self, Expr mapper, Map<BindingSchema.Field, FieldDesc> nestedReaders,
            Map<BindingSchema.Field, FieldDesc> arrayTemplates,
            Map<Class<?>, MethodDesc> wireEnumHelpers,
            Const cNull, MethodDesc mPeek, MethodDesc mReadNull,
            Const cString, Const cNumber, Const cTrue, Const cFalse,
            MethodDesc mReadString, MethodDesc mReadLong, MethodDesc mLongValue,
            MethodDesc mReadInt, MethodDesc mIntValue, MethodDesc mReadBool, MethodDesc mBoolValue) {
        Class<?> javaType = field.javaType();
        switch (field.kind()) {
            case STRING -> {
                ifNotFallback(e, e.eq(peek, cString));
                LocalVar v = e.localVar("v_" + field.javaName(),
                        e.invokeVirtual(mReadString, cursor));
                e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                e.set(value, v);
            }
            case ENUM -> {
                // Plain or wire-named enums (schema eligibility). The wire
                // value must be a string; non-string values fall back so
                // the tree path reproduces its own coercion (numbers bind
                // null); an unknown constant falls back so the tree reports
                // the error with its exact attribution.
                ifNotFallback(e, e.eq(peek, cString));
                MethodDesc wireHelper = wireEnumHelpers.get(javaType);
                if (wireHelper != null) {
                    // Wire-named: the baked helper classifies the quoted
                    // token against the spelling tables (issue #277) — no
                    // String allocation, no equals chain — and returns null
                    // for unknown, escaped, or malformed values, so the
                    // tree path reports the error with its attribution.
                    LocalVar v = e.localVar("v_" + field.javaName(),
                            e.invokeVirtual(wireHelper, self, cursor));
                    e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                    e.set(value, v);
                } else {
                    LocalVar v = e.localVar("v_" + field.javaName(),
                            e.invokeVirtual(M_READ_ENUM, cursor, Const.of(javaType)));
                    e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                    e.set(value, e.cast(v, javaType));
                }
            }
            case RECORD -> {
                // Nested eligible type: delegate to its colocated reader at
                // the cursor, prepending the field wire name on user
                // constructor/setter failure while falling back on non-user
                // failures (#206/#7/#262).
                e.set(value, e.cast(e.invokeStatic(M_READ_ELEMENT_FIELD,
                        List.of(e.get(self.field(nestedReaders.get(field))), cursor, mapper,
                                Const.of(field.wireName()))),
                        javaType));
            }
            case LIST, SET, ARRAY -> {
                if (BindingSchema.isPrimitiveArray(field.kind(), javaType)) {
                    e.set(value, emitPrimitiveArrayValue(e, javaType, cursor));
                } else {
                    e.set(value, emitCollectionValue(e, field.kind(), field.javaType(),
                            BindingSchema.collectionElementClass(field), field.javaName(),
                            cursor, self, mapper, field, nestedReaders, arrayTemplates,
                            wireEnumHelpers,
                            cNull, mPeek, mReadNull,
                            cString, cNumber, cTrue, cFalse,
                            mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                            mReadBool, mBoolValue));
                }
            }
            case MAP -> {
                e.set(value, emitMapValue(e, BindingSchema.mapValueClass(field), field.javaName(),
                        cursor, self, mapper, field, nestedReaders, wireEnumHelpers,
                        cNull, mPeek, mReadNull,
                        cString, cNumber, cTrue, cFalse,
                        mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                        mReadBool, mBoolValue));
            }
            case OPTIONAL -> {
                java.lang.reflect.Type innerType = BindingSchema.optionalInnerType(field);
                Class<?> innerClass = rawClassOf(innerType);
                TypeConverter.Kind innerKind = TypeConverter.resolveKind(innerClass, innerType);
                if (BindingSchema.isPrimitiveArray(innerKind, innerClass)) {
                    e.set(value, e.invokeStatic(M_OPTIONAL_OF,
                            emitPrimitiveArrayValue(e, innerClass, cursor)));
                } else if (innerKind == TypeConverter.Kind.LIST || innerKind == TypeConverter.Kind.SET
                        || innerKind == TypeConverter.Kind.ARRAY) {
                    Expr coll = emitCollectionValue(e, innerKind, innerClass,
                            BindingSchema.collectionElementClass(innerKind, innerClass, innerType),
                            field.javaName(),
                            cursor, self, mapper, field, nestedReaders, arrayTemplates,
                            wireEnumHelpers,
                            cNull, mPeek, mReadNull,
                            cString, cNumber, cTrue, cFalse,
                            mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                            mReadBool, mBoolValue);
                    e.set(value, e.invokeStatic(M_OPTIONAL_OF, coll));
                } else if (innerKind == TypeConverter.Kind.MAP) {
                    Expr map = emitMapValue(e,
                            BindingSchema.mapValueClass(innerKind, innerClass, innerType),
                            field.javaName(),
                            cursor, self, mapper, field, nestedReaders, wireEnumHelpers,
                            cNull, mPeek, mReadNull,
                            cString, cNumber, cTrue, cFalse,
                            mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                            mReadBool, mBoolValue);
                    e.set(value, e.invokeStatic(M_OPTIONAL_OF, map));
                } else {
                    Expr inner = emitElementDecode(e, innerKind, innerClass, peek,
                            cursor, self, mapper, field, null, false, nestedReaders, wireEnumHelpers,
                            cString, cNumber, cTrue, cFalse,
                            mReadString, mReadLong, mLongValue, mReadInt, mIntValue,
                            mReadBool, mBoolValue);
                    e.set(value, e.invokeStatic(M_OPTIONAL_OF, inner));
                }
            }
            case INT -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(mReadInt, cursor));
                LocalVar holder = e.localVar("h_" + field.javaName(),
                        e.invokeVirtual(mIntValue, cursor));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case LONG -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(mReadLong, cursor));
                LocalVar holder = e.localVar("h_" + field.javaName(),
                        e.invokeVirtual(mLongValue, cursor));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case DOUBLE, FLOAT -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(M_READ_DOUBLE, cursor));
                LocalVar holder = e.localVar("h_" + field.javaName(),
                        e.invokeVirtual(field.kind() == TypeConverter.Kind.DOUBLE
                                ? M_DOUBLE_VALUE : M_FLOAT_VALUE, cursor));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case BOOLEAN -> {
                // Single readBoolean() path (issue #276): the peek already
                // classified the literal, so one readBoolean()+booleanValue()
                // pair serves both TRUE and FALSE — matching the codegen
                // twin's combined check instead of a branch per literal.
                e.if_(e.ne(peek, cTrue), t -> t.if_(t.ne(peek, cFalse),
                        f -> f.throw_(f.getStaticField(FALLBACK_INSTANCE))));
                ifNotFallback(e, e.invokeVirtual(mReadBool, cursor));
                LocalVar holder = e.localVar("h_" + field.javaName(),
                        e.invokeVirtual(mBoolValue, cursor));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case SHORT -> {
                LocalVar holder = e.localVar("h_" + field.javaName(), e.invokeStatic(M_DR_SHORT, cursor, peek));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case BYTE -> {
                LocalVar holder = e.localVar("h_" + field.javaName(), e.invokeStatic(M_DR_BYTE, cursor, peek));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case CHAR -> {
                LocalVar holder = e.localVar("h_" + field.javaName(), e.invokeStatic(M_DR_CHAR, cursor, peek));
                e.set(value, javaType.isPrimitive() ? holder : e.box(holder));
            }
            case BIG_DECIMAL -> e.set(value, e.invokeStatic(M_DR_BIG_DECIMAL, cursor, peek));
            case BIG_INTEGER -> e.set(value, e.invokeStatic(M_DR_BIG_INTEGER, cursor, peek));
            case UUID -> e.set(value, e.invokeStatic(M_DR_UUID, cursor, peek));
            case INSTANT -> e.set(value, e.invokeStatic(M_DR_INSTANT, cursor, peek));
            case LOCAL_DATE -> e.set(value, e.invokeStatic(M_DR_LOCAL_DATE, cursor, peek));
            case LOCAL_TIME -> e.set(value, e.invokeStatic(M_DR_LOCAL_TIME, cursor, peek));
            case LOCAL_DATE_TIME -> e.set(value, e.invokeStatic(M_DR_LOCAL_DATE_TIME, cursor, peek));
            case OFFSET_DATE_TIME -> e.set(value, e.invokeStatic(M_DR_OFFSET_DATE_TIME, cursor, peek));
            case ZONED_DATE_TIME -> e.set(value, e.invokeStatic(M_DR_ZONED_DATE_TIME, cursor, peek));
            case DURATION -> e.set(value, e.invokeStatic(M_DR_DURATION, cursor, peek));
            case BYTE_ARRAY -> e.set(value, e.invokeStatic(M_DR_BYTE_ARRAY_B64, cursor, peek));
            case BYTE_BUFFER -> e.set(value, e.invokeStatic(M_DR_BYTE_BUFFER, cursor, peek));
            default -> throw new IllegalArgumentException(
                    "jjq: field '" + field.wireName() + "' has kind " + field.kind());
        }
    }

    private static Expr emitPrimitiveArrayValue(BlockCreator e, Class<?> arrayType, Expr cursor) {
        MethodDesc m;
        if (arrayType == int[].class) m = M_DR_INT_ARRAY;
        else if (arrayType == long[].class) m = M_DR_LONG_ARRAY;
        else if (arrayType == double[].class) m = M_DR_DOUBLE_ARRAY;
        else if (arrayType == float[].class) m = M_DR_FLOAT_ARRAY;
        else if (arrayType == boolean[].class) m = M_DR_BOOLEAN_ARRAY;
        else if (arrayType == short[].class) m = M_DR_SHORT_ARRAY;
        else if (arrayType == byte[].class) m = M_DR_BYTE_ARRAY;
        else if (arrayType == char[].class) m = M_DR_CHAR_ARRAY;
        else throw new IllegalArgumentException("jjq: unsupported primitive array " + arrayType.getName());
        return e.invokeStatic(m, cursor);
    }

    private static Expr emitMapValue(BlockCreator e, Class<?> valueClass, String javaName,
            Expr cursor, Expr self, Expr mapper, BindingSchema.Field owner,
            Map<BindingSchema.Field, FieldDesc> nestedReaders,
            Map<Class<?>, MethodDesc> wireEnumHelpers,
            Const cNull, MethodDesc mPeek, MethodDesc mReadNull,
            Const cString, Const cNumber, Const cTrue, Const cFalse,
            MethodDesc mReadString, MethodDesc mReadLong, MethodDesc mLongValue,
            MethodDesc mReadInt, MethodDesc mIntValue, MethodDesc mReadBool, MethodDesc mBoolValue) {
        ifNotFallback(e, e.invokeVirtual(M_BEGIN_OBJECT, cursor));
        TypeConverter.Kind valueKind = TypeConverter.resolveKind(valueClass, valueClass);
        LocalVar map = e.localVar("m_" + javaName, java.util.LinkedHashMap.class,
                e.new_(ConstructorDesc.of(java.util.LinkedHashMap.class)));
        e.while_(cond -> cond.yield(cond.invokeVirtual(M_NEXT_FIELD, cursor)), body -> {
            LocalVar key = body.localVar("mk_" + javaName,
                    body.invokeVirtual(M_READ_OBJECT_KEY, cursor));
            body.ifNull(key, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
            body.if_(body.invokeVirtual(M_MAP_CONTAINS_KEY, map, key),
                    t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
            ifNotFallback(body, body.invokeVirtual(M_EXPECT_COLON, cursor));
            LocalVar valPeek = body.localVar("pkv_" + javaName,
                    body.invokeVirtual(mPeek, cursor));
            body.ifElse(body.eq(valPeek, cNull),
                    t -> {
                        ifNotFallback(t, t.invokeVirtual(mReadNull, cursor));
                        t.invokeVirtual(M_MAP_PUT, map, key, Const.ofNull(Object.class));
                    },
                    el -> el.invokeVirtual(M_MAP_PUT, map, key,
                            emitElementDecode(el, valueKind, valueClass, valPeek,
                                    cursor, self, mapper, owner, key, false, nestedReaders,
                                    wireEnumHelpers,
                                    cString, cNumber, cTrue, cFalse,
                                    mReadString, mReadLong, mLongValue, mReadInt,
                                    mIntValue, mReadBool, mBoolValue)));
        });
        return map;
    }

    /** Throw the fallback signal unless the condition holds. */
    /**
     * Emit one collection value (list/set/array field or Optional inner)
     * and return it as an expression: the element loop, the collection
     * construction mirroring the tree path's factories exactly, and the
     * typed toArray for array targets. Callers own the field-local store
     * (or the Optional wrap).
     */
    private static Expr emitCollectionValue(BlockCreator e, TypeConverter.Kind kind,
            Class<?> declaredType, Class<?> elementClass, String javaName,
            Expr cursor, Expr self, Expr mapper, BindingSchema.Field owner,
            Map<BindingSchema.Field, FieldDesc> nestedReaders,
            Map<BindingSchema.Field, FieldDesc> arrayTemplates,
            Map<Class<?>, MethodDesc> wireEnumHelpers,
            Const cNull, MethodDesc mPeek, MethodDesc mReadNull,
            Const cString, Const cNumber, Const cTrue, Const cFalse,
            MethodDesc mReadString, MethodDesc mReadLong, MethodDesc mLongValue,
            MethodDesc mReadInt, MethodDesc mIntValue, MethodDesc mReadBool, MethodDesc mBoolValue) {
        ifNotFallback(e, e.invokeVirtual(M_BEGIN_ARRAY, cursor));
        TypeConverter.Kind elementKind = TypeConverter.resolveKind(elementClass, elementClass);
        if (kind == TypeConverter.Kind.ARRAY) {
            // Array targets: the loop materializes through a typed toArray
            // on the cached zero-length template (mirroring the tree
            // path's exact-sized Array.newInstance result in content and
            // type).
            LocalVar list = e.localVar("c_" + javaName, java.util.ArrayList.class,
                    e.new_(ConstructorDesc.of(java.util.ArrayList.class)));
            LocalVar idx = elementKind == TypeConverter.Kind.RECORD
                    ? e.localVar("idx_" + javaName, 0) : null;
            e.while_(cond -> cond.yield(cond.invokeVirtual(M_NEXT_ELEMENT, cursor)), body -> {
                LocalVar elementPeek = body.localVar("pke_" + javaName,
                        body.invokeVirtual(mPeek, cursor));
                body.ifElse(body.eq(elementPeek, cNull),
                        t -> {
                            ifNotFallback(t, t.invokeVirtual(mReadNull, cursor));
                            t.invokeVirtual(M_LIST_ADD, list, Const.ofNull(Object.class));
                        },
                        el -> el.invokeVirtual(M_LIST_ADD, list,
                                emitElementDecode(el, elementKind, elementClass, elementPeek,
                                        cursor, self, mapper, owner, idx, true, nestedReaders,
                                        wireEnumHelpers,
                                        cString, cNumber, cTrue, cFalse,
                                        mReadString, mReadLong, mLongValue, mReadInt,
                                        mIntValue, mReadBool, mBoolValue)));
                if (idx != null) {
                    body.set(idx, body.add(idx, Const.of(1)));
                }
            });
            return e.cast(e.invokeVirtual(M_LIST_TO_ARRAY, list,
                    e.get(self.field(arrayTemplates.get(owner)))), declaredType);
        }
        boolean isSet = kind == TypeConverter.Kind.SET;
        Class<?> impl = isSet
                ? (declaredType == java.util.HashSet.class
                        ? java.util.HashSet.class : java.util.LinkedHashSet.class)
                : java.util.ArrayList.class;
        MethodDesc mAdd = isSet ? M_SET_ADD : M_LIST_ADD;
        LocalVar collection = e.localVar("c_" + javaName, impl,
                e.new_(ConstructorDesc.of(impl)));
        LocalVar idx = elementKind == TypeConverter.Kind.RECORD
                ? e.localVar("idx_" + javaName, 0) : null;
        e.while_(cond -> cond.yield(cond.invokeVirtual(M_NEXT_ELEMENT, cursor)), body -> {
            LocalVar elementPeek = body.localVar("pke_" + javaName,
                    body.invokeVirtual(mPeek, cursor));
            body.ifElse(body.eq(elementPeek, cNull),
                    t -> {
                        ifNotFallback(t, t.invokeVirtual(mReadNull, cursor));
                        t.invokeVirtual(mAdd, collection, Const.ofNull(Object.class));
                    },
                    el -> el.invokeVirtual(mAdd, collection,
                            emitElementDecode(el, elementKind, elementClass, elementPeek,
                                    cursor, self, mapper, owner, idx, true, nestedReaders,
                                    wireEnumHelpers,
                                    cString, cNumber, cTrue, cFalse,
                                    mReadString, mReadLong, mLongValue, mReadInt,
                                    mIntValue, mReadBool, mBoolValue)));
            if (idx != null) {
                body.set(idx, body.add(idx, Const.of(1)));
            }
        });
        return collection;
    }

    /**
     * Emit the decode of ONE collection element (list/set/array fields):
     * the same shape checks and cursor reads as the scalar, enum and
     * nested-record field cases, but returning the element expression
     * instead of storing into a field local. Any mismatch (including an
     * unknown enum constant) throws the fallback signal, so the whole
     * document falls back and the tree path reports the indexed error
     * path. Elements are never primitive-typed (generic type arguments and
     * non-primitive array components), so scalars box unconditionally.
     * Keep in sync with emitTypedRead's scalar cases — coercion changes
     * move both.
     */
    private static Expr emitElementDecode(BlockCreator e, TypeConverter.Kind kind,
            Class<?> javaType, Expr peek, Expr cursor, Expr self, Expr mapper,
            BindingSchema.Field owner, Expr indexOrKey, boolean isIndex,
            Map<BindingSchema.Field, FieldDesc> nestedReaders,
            Map<Class<?>, MethodDesc> wireEnumHelpers,
            Const cString, Const cNumber, Const cTrue, Const cFalse,
            MethodDesc mReadString, MethodDesc mReadLong, MethodDesc mLongValue,
            MethodDesc mReadInt, MethodDesc mIntValue, MethodDesc mReadBool, MethodDesc mBoolValue) {
        switch (kind) {
            case STRING -> {
                ifNotFallback(e, e.eq(peek, cString));
                LocalVar v = e.localVar("ev", e.invokeVirtual(mReadString, cursor));
                e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                return v;
            }
            case INT -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(mReadInt, cursor));
                return e.box(e.localVar("eh", e.invokeVirtual(mIntValue, cursor)));
            }
            case LONG -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(mReadLong, cursor));
                return e.box(e.localVar("eh", e.invokeVirtual(mLongValue, cursor)));
            }
            case DOUBLE, FLOAT -> {
                ifNotFallback(e, e.eq(peek, cNumber));
                ifNotFallback(e, e.invokeVirtual(M_READ_DOUBLE, cursor));
                return e.box(e.localVar("eh", e.invokeVirtual(
                        kind == TypeConverter.Kind.DOUBLE ? M_DOUBLE_VALUE : M_FLOAT_VALUE,
                        cursor)));
            }
            case BOOLEAN -> {
                // Single readBoolean() path (issue #276) — the field-case twin.
                e.if_(e.ne(peek, cTrue), t -> t.if_(t.ne(peek, cFalse),
                        f -> f.throw_(f.getStaticField(FALLBACK_INSTANCE))));
                ifNotFallback(e, e.invokeVirtual(mReadBool, cursor));
                return e.box(e.localVar("eh", e.invokeVirtual(mBoolValue, cursor)));
            }
            case SHORT -> { return e.box(e.localVar("eh", e.invokeStatic(M_DR_SHORT, cursor, peek))); }
            case BYTE -> { return e.box(e.localVar("eh", e.invokeStatic(M_DR_BYTE, cursor, peek))); }
            case CHAR -> { return e.box(e.localVar("eh", e.invokeStatic(M_DR_CHAR, cursor, peek))); }
            case BIG_DECIMAL -> { return e.invokeStatic(M_DR_BIG_DECIMAL, cursor, peek); }
            case BIG_INTEGER -> { return e.invokeStatic(M_DR_BIG_INTEGER, cursor, peek); }
            case UUID -> { return e.invokeStatic(M_DR_UUID, cursor, peek); }
            case INSTANT -> { return e.invokeStatic(M_DR_INSTANT, cursor, peek); }
            case LOCAL_DATE -> { return e.invokeStatic(M_DR_LOCAL_DATE, cursor, peek); }
            case LOCAL_TIME -> { return e.invokeStatic(M_DR_LOCAL_TIME, cursor, peek); }
            case LOCAL_DATE_TIME -> { return e.invokeStatic(M_DR_LOCAL_DATE_TIME, cursor, peek); }
            case OFFSET_DATE_TIME -> { return e.invokeStatic(M_DR_OFFSET_DATE_TIME, cursor, peek); }
            case ZONED_DATE_TIME -> { return e.invokeStatic(M_DR_ZONED_DATE_TIME, cursor, peek); }
            case DURATION -> { return e.invokeStatic(M_DR_DURATION, cursor, peek); }
            case BYTE_ARRAY -> { return e.invokeStatic(M_DR_BYTE_ARRAY_B64, cursor, peek); }
            case BYTE_BUFFER -> { return e.invokeStatic(M_DR_BYTE_BUFFER, cursor, peek); }
            case ENUM -> {
                ifNotFallback(e, e.eq(peek, cString));
                MethodDesc wireHelper = wireEnumHelpers.get(javaType);
                if (wireHelper != null) {
                    // Byte-level spelling match (issue #277) — the field-case twin.
                    LocalVar v = e.localVar("ev", e.invokeVirtual(wireHelper, self, cursor));
                    e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                    return v;
                }
                LocalVar v = e.localVar("ev",
                        e.invokeVirtual(M_READ_ENUM, cursor, Const.of(javaType)));
                e.ifNull(v, t -> t.throw_(t.getStaticField(FALLBACK_INSTANCE)));
                return e.cast(v, javaType);
            }
            case RECORD -> {
                // Nested eligible element: propagate user constructor/setter
                // failures with their enclosing path segment(s) while falling
                // back on non-user failures (#262).
                Expr reader = e.get(self.field(nestedReaders.get(owner)));
                if (indexOrKey == null) {
                    return e.cast(e.invokeStatic(M_READ_ELEMENT_FIELD,
                            List.of(reader, cursor, mapper, Const.of(owner.wireName()))),
                            javaType);
                }
                return e.cast(e.invokeStatic(isIndex ? M_READ_ELEMENT_INDEX : M_READ_ELEMENT_KEY,
                        List.of(reader, cursor, mapper, Const.of(owner.wireName()), indexOrKey)),
                        javaType);
            }
            default -> throw new IllegalArgumentException(
                    "jjq: unsupported collection element kind " + kind);
        }
    }

    private static void ifNotFallback(BlockCreator bc, Expr condition) {
        bc.ifNot(condition, b -> b.throw_(b.getStaticField(FALLBACK_INSTANCE)));
    }

    /**
     * Emit the serialization fallback both paths share: per-constant wire
     * names first (baked if-chain, no map allocation), else {@code name()}.
     * The caller must invoke this in tail position: every path returns.
     * Mirrors {@code TypeConverter} exactly, including the accessor-absent
     * shape.
     */
    private static void emitWriteFallback(BlockCreator bc, LocalVar bound,
            TypeConverter.EnumHandlers handlers) {
        LocalVar name = bc.localVar("name", bc.invokeVirtual(
                MethodDesc.of(Enum.class, "name", String.class), bound));
        for (var entry : handlers.wireNames().entrySet()) {
            bc.if_(bc.invokeVirtual(
                    MethodDesc.of(String.class, "equals", boolean.class, Object.class),
                    name, Const.of(entry.getKey())),
                    then -> then.return_(bc.invokeStatic(
                            MethodDesc.of(JqString.class, "of", JqString.class, String.class),
                            List.of(Const.of(entry.getValue())))));
        }
        bc.return_(bc.invokeStatic(
                MethodDesc.of(JqString.class, "of", JqString.class, String.class),
                List.of(name)));
    }

    /** Test/legacy entry point assuming default mapper options and no JSON-B capability. */
    void registerForReflection(JjqRestReplacementBuildItem restReplacement,
            CombinedIndexBuildItem combinedIndex,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqRestModelsBuildItem> restModelItems,
            BuildProducer<ReflectiveClassBuildItem> reflective) {
        registerForReflection(ProducerOptions.defaults(false), false, restReplacement,
                combinedIndex, mappedTypes, List.of(), polyFamilies, restModelItems,
                reflective, m -> {});
    }

    @BuildStep
    void registerForReflection(JjqBuildTimeConfig config,
            Capabilities capabilities,
            JjqRestReplacementBuildItem restReplacement,
            CombinedIndexBuildItem combinedIndex,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqEnumBindingBuildItem> enumBindings,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqRestModelsBuildItem> restModelItems,
            BuildProducer<ReflectiveClassBuildItem> reflective,
            BuildProducer<ReflectiveMethodBuildItem> reflectiveMethods) {
        registerForReflection(mapperOptions(config),
                capabilities.isPresent(Capability.JSONB),
                restReplacement, combinedIndex, mappedTypes, enumBindings,
                polyFamilies, restModelItems, reflective, reflectiveMethods);
    }

    void registerForReflection(ProducerOptions options,
            boolean jsonbPresent,
            JjqRestReplacementBuildItem restReplacement,
            CombinedIndexBuildItem combinedIndex,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqEnumBindingBuildItem> enumBindings,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqRestModelsBuildItem> restModelItems,
            BuildProducer<ReflectiveClassBuildItem> reflective,
            BuildProducer<ReflectiveMethodBuildItem> reflectiveMethods) {
        IndexView index = combinedIndex.getIndex();
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        Set<String> models = new LinkedHashSet<>();
        if (restReplacement.enabled()) {
            models.addAll(JjqRestModelsBuildItem.single(restModelItems).allModelTypes());
        }

        Set<DotName> roots = new LinkedHashSet<>();
        for (JjqMappedTypeBuildItem type : mappedTypes) {
            roots.add(DotName.createSimple(type.getClassName()));
        }
        for (JjqPolyFamilyBuildItem family : polyFamilies) {
            roots.add(DotName.createSimple(family.getClassName()));
        }

        // Hibernate stores these fields as JSON/XML through the jjq
        // FormatMappers; the runtime reflection fallback needs the field and
        // nested model metadata in native images, independent of REST
        // replacement mode.
        List<Type> hibernateJsonFields = new ArrayList<>();
        for (AnnotationInstance annotation : index.getAnnotations(JDBC_TYPE_CODE)) {
            if (isJjqJdbcType(annotation)) {
                Type type = jdbcTypeTarget(annotation.target());
                if (type != null) {
                    hibernateJsonFields.add(type);
                }
            }
        }
        models.addAll(RestModelDiscovery.expandTypes(index, hibernateJsonFields, loader));

        // Explicit reflection targets (builders, converters, package-info,
        // @JqAdapter target types) are never skipped even when fast paths
        // are guaranteed for compiled model types.
        Set<DotName> explicitRoots = new LinkedHashSet<>();

        // Builder and converter classes are referenced only from
        // annotations, so the model closure never reaches them. Register
        // them for the reflection fallback used when a generated mapping is
        // absent or the enum/creator path is not directly expressible.
        for (DotName annotationName : List.of(JQ_BUILDER, JQ_CONVERTER,
                JSON_DESERIALIZE, TOOLS_JSON_DESERIALIZE,
                JSONB_TYPE_ADAPTER, JSONB_VISIBILITY,
                JSONB_TYPE_SERIALIZER, JSONB_TYPE_DESERIALIZER)) {
            for (AnnotationInstance annotation : index.getAnnotations(annotationName)) {
                DotName target = reflectedAnnotationClass(annotation, annotationName);
                if (target != null && !VOID.equals(target)) {
                    roots.add(target);
                    explicitRoots.add(target);
                }
            }
        }
        // package-info classes carry package-level JSON-B annotations read
        // through Package.getAnnotation by the runtime bridge.
        for (String packageAnnotation : List.of(
                "jakarta.json.bind.annotation.JsonbNillable",
                "jakarta.json.bind.annotation.JsonbDateFormat",
                "jakarta.json.bind.annotation.JsonbNumberFormat",
                "jakarta.json.bind.annotation.JsonbTypeAdapter",
                "jakarta.json.bind.annotation.JsonbTypeSerializer",
                "jakarta.json.bind.annotation.JsonbTypeDeserializer",
                "jakarta.json.bind.annotation.JsonbVisibility")) {
            for (AnnotationInstance annotation
                    : index.getAnnotations(DotName.createSimple(packageAnnotation))) {
                if (annotation.target() != null
                        && annotation.target().kind() == AnnotationTarget.Kind.CLASS) {
                    ClassInfo targetClass = annotation.target().asClass();
                    if (targetClass.name().local().equals("package-info")) {
                        roots.add(targetClass.name());
                        explicitRoots.add(targetClass.name());
                    }
                }
            }
        }

        // @JqAdapter names its policy methods instead of a converter class:
        // the methods live on the annotated element's declared type, which
        // ClassMapping invokes reflectively when no generated mapping is
        // present, so that target type needs the same registration.
        for (AnnotationInstance annotation : index.getAnnotations(JQ_ADAPTER)) {
            Type target = adapterTargetType(annotation.target());
            if (target != null) {
                collectRootType(target, roots);
                collectRootType(target, explicitRoots);
            }
        }

        models.addAll(RestModelDiscovery.expand(index, roots, loader));

        Set<String> explicitReflectiveTargets = new LinkedHashSet<>();
        for (DotName name : explicitRoots) {
            explicitReflectiveTargets.add(name.toString());
        }

        // When no runtime escape hatch can disable compile-time generated
        // mappings / enum bindings / baked polymorphic tables, types served
        // entirely by zero-reflection generated code can skip or narrow
        // native-image reflection metadata.
        boolean fastPathsGuaranteed = !jsonbPresent
                && !anyCustomBridgeInIndex(index, loader)
                && index.getAllKnownImplementors(JQ_MAPPER_CUSTOMIZER).isEmpty()
                && !hasCustomMapperProducer(index)
                && index.getAnnotations(CLIENT_OBJECT_MAPPER).isEmpty()
                && index.getAnnotations(CUSTOM_SERIALIZATION).isEmpty()
                && index.getAnnotations(CUSTOM_DESERIALIZATION).isEmpty()
                && options.generatedMappingsEnabled()
                && !options.hasIntrospectionOverrides()
                && !options.acceptCaseInsensitiveProperties()
                && !options.acceptCaseInsensitiveEnums()
                && !options.readUnknownEnumValuesAsNull()
                && !options.acceptSingleValueAsArray()
                && !options.failOnNullForPrimitives()
                && !options.orderMapEntriesByKeys()
                && !options.writeDatesAsTimestamps()
                && !options.failOnEmptyBeans()
                && options.parseOptions().duplicatePolicy() == ParseOptions.DuplicatePolicy.REJECT;

        Set<String> compiledEnumNames = Set.of();
        Set<String> verifiedMappedRecords = Set.of();
        Set<String> bakedKeyOnlyInterfaces = Set.of();
        Set<String> bakedTypeInterfaces = Set.of();
        if (fastPathsGuaranteed) {
            compiledEnumNames = new LinkedHashSet<>();
            for (JjqEnumBindingBuildItem binding : enumBindings) {
                compiledEnumNames.add(binding.getEnumClassName());
            }
            verifiedMappedRecords = verifiedZeroReflectionRecords(index, mappedTypes, loader);
            bakedKeyOnlyInterfaces = new LinkedHashSet<>();
            bakedTypeInterfaces = new LinkedHashSet<>();
            for (JjqPolyFamilyBuildItem family : polyFamilies) {
                ClassInfo info = index.getClassByName(DotName.createSimple(family.getClassName()));
                if (info == null || !info.isInterface()) {
                    continue;
                }
                boolean hasDiscriminator = info.hasDeclaredAnnotation(JQ_TYPE)
                        || info.hasDeclaredAnnotation(JSON_TYPE_INFO)
                        || info.hasDeclaredAnnotation(JSONB_TYPE_INFO);
                if (hasDiscriminator) {
                    bakedTypeInterfaces.add(family.getClassName());
                } else if (info.hasDeclaredAnnotation(JQ_KEYS)) {
                    bakedKeyOnlyInterfaces.add(family.getClassName());
                }
            }
        }

        for (String modelClass : models) {
            if (fastPathsGuaranteed && !explicitReflectiveTargets.contains(modelClass)) {
                if (compiledEnumNames.contains(modelClass)
                        || verifiedMappedRecords.contains(modelClass)
                        || bakedKeyOnlyInterfaces.contains(modelClass)) {
                    continue;
                }
                if (bakedTypeInterfaces.contains(modelClass)) {
                    // PolyMapping.resolvePolyMember inspects @JqType / permitted
                    // subclasses on ancestor interfaces; class-level metadata
                    // suffices without registering methods, constructors, or fields.
                    reflective.produce(ReflectiveClassBuildItem.builder(modelClass)
                            .constructors(false).methods(false).fields(false)
                            .reason("jjq: polymorphic interface metadata for subtype resolution")
                            .build());
                    continue;
                }
                ClassInfo info = index.getClassByName(DotName.createSimple(modelClass));
                if (info != null && info.isEnum() && info.annotations().isEmpty()) {
                    // Plain unannotated enums only need static values() for
                    // Enum.valueOf / getEnumConstants (annotated enums that fell
                    // back from _EnumBinding keep full registration).
                    MethodInfo valuesMethod = info.method("values");
                    if (valuesMethod != null) {
                        reflectiveMethods.produce(new ReflectiveMethodBuildItem(
                                "jjq: plain enum valueOf lookup", valuesMethod));
                    } else {
                        reflective.produce(ReflectiveClassBuildItem.builder(modelClass)
                                .constructors(false).methods()
                                .reason("jjq: plain enum valueOf lookup")
                                .build());
                    }
                    continue;
                }
            }
            reflective.produce(ReflectiveClassBuildItem.builder(modelClass)
                    .methods().constructors().fields()
                    .reason("jjq: native-image reflection for model types")
                    .build());
        }
        for (JjqMappedTypeBuildItem type : mappedTypes) {
            // Weak: the processor may not have run for this type (documented
            // reflection fallback) — a missing class must not fail the build.
            reflective.produce(ReflectiveClassBuildItem.builder(type.getMappingClassName())
                    .weak(true).constructors()
                    .reason("jjq: generated mapping fallback loading (JqMapper.loadGenerated)")
                    .build());
        }
    }

    /**
     * Whether any user bean defines a {@code @Produces} method or field
     * returning {@link JqMapper} (which supersedes the extension's
     * {@code @Reserve} producer and could use arbitrary runtime options).
     */
    private static boolean hasCustomMapperProducer(IndexView index) {
        for (AnnotationInstance produces : index.getAnnotations(PRODUCES)) {
            AnnotationTarget target = produces.target();
            if (target == null) {
                continue;
            }
            if (target.kind() == AnnotationTarget.Kind.METHOD) {
                MethodInfo method = target.asMethod();
                if (!PRODUCER_CLASS.equals(method.declaringClass().name().toString())
                        && JQ_MAPPER.equals(method.returnType().name())) {
                    return true;
                }
            } else if (target.kind() == AnnotationTarget.Kind.FIELD) {
                FieldInfo field = target.asField();
                if (!PRODUCER_CLASS.equals(field.declaringClass().name().toString())
                        && JQ_MAPPER.equals(field.type().name())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@code @JqMapped} Java records whose compile-time {@code *_JqMapping} is
     * loadable on the classpath and covers views and secure fields without
     * runtime reflection. Mutable POJOs are excluded because
     * {@code JqMapper.updateValue} and private-field handles use reflection,
     * and records with class-level runtime annotations (such as {@code @JqId}
     * or {@code @JqName}) keep their registration.
     */
    private static Set<String> verifiedZeroReflectionRecords(IndexView index,
            List<JjqMappedTypeBuildItem> mappedTypes, ClassLoader loader) {
        Set<String> verified = new LinkedHashSet<>();
        for (JjqMappedTypeBuildItem type : mappedTypes) {
            ClassInfo info = index.getClassByName(DotName.createSimple(type.getClassName()));
            if (info == null || !info.isRecord() || hasRuntimeClassAnnotations(info)) {
                continue;
            }
            Class<?> mappingCls;
            try {
                mappingCls = Class.forName(type.getMappingClassName(), false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                continue;
            }
            if (!GeneratedMapping.class.isAssignableFrom(mappingCls)) {
                continue;
            }
            if (hasDeclaredMethod(index, type.getMappingClassName(), mappingCls, "supportsViews")
                    && hasDeclaredMethod(index, type.getMappingClassName(), mappingCls,
                            "supportsSecureFields")) {
                verified.add(type.getClassName());
            }
        }
        return verified;
    }

    private static boolean hasRuntimeClassAnnotations(ClassInfo info) {
        for (DotName annotation : RUNTIME_CLASS_ANNOTATIONS) {
            if (info.hasDeclaredAnnotation(annotation)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJjqJdbcType(AnnotationInstance annotation) {
        AnnotationValue value = annotation.value();
        if (value == null || value.kind() != AnnotationValue.Kind.INTEGER) {
            return false;
        }
        int code = value.asInt();
        return code == SQL_JSON || code == SQL_JSON_ARRAY
                || code == SQL_XML || code == SQL_XML_ARRAY;
    }

    private static Type jdbcTypeTarget(AnnotationTarget target) {
        return switch (target.kind()) {
            case FIELD -> target.asField().type();
            case METHOD -> {
                MethodInfo method = target.asMethod();
                yield method.returnType().kind() == Type.Kind.VOID ? null : method.returnType();
            }
            default -> null;
        };
    }

    /**
     * Declared type carrying a {@code @JqAdapter} element: a field, a record
     * component, or (for the accessor propagation) a zero-arg method's
     * return type.
     */
    private static Type adapterTargetType(AnnotationTarget target) {
        return switch (target.kind()) {
            case FIELD -> target.asField().type();
            case RECORD_COMPONENT -> target.asRecordComponent().type();
            case METHOD -> {
                MethodInfo method = target.asMethod();
                yield method.parametersCount() == 0
                        && method.returnType().kind() != Type.Kind.VOID ? method.returnType() : null;
            }
            default -> null;
        };
    }

    private static void collectRootType(Type type, java.util.Set<DotName> roots) {
        if (type == null) {
            return;
        }
        switch (type.kind()) {
            case CLASS -> roots.add(type.asClassType().name());
            case PARAMETERIZED_TYPE -> roots.add(type.asParameterizedType().name());
            case ARRAY -> collectRootType(type.asArrayType().componentType(), roots);
            default -> {
                // Primitive adapters are rejected at mapping build time.
            }
        }
    }

    private static DotName reflectedAnnotationClass(AnnotationInstance annotation,
            DotName annotationName) {
        AnnotationValue value;
        if (annotationName.equals(JSON_DESERIALIZE) || annotationName.equals(TOOLS_JSON_DESERIALIZE)) {
            value = annotation.value("builder");
        } else {
            value = annotation.value();
        }
        if (value == null || value.kind() != AnnotationValue.Kind.CLASS) {
            return null;
        }
        return value.asClass().name();
    }

    /**
     * Build the CDI mapper without reflection: mappings and bridges are
     * discovered here, then a producer class is generated whose body
     * constructs every instance with direct constructor calls. Generated
     * mappings missing from the classpath are skipped (the runtime
     * reflection fallback still covers them); bridges must load, whether
     * they come from an explicit module dependency or a
     * {@code META-INF/services} registration. CDI-bean bridges are
     * registered by the producer at runtime (issue #295).
     */
    @BuildStep
    void createMapperBean(JjqBuildTimeConfig config,
            JjqRestReplacementBuildItem restReplacement,
            CurateOutcomeBuildItem curateOutcome,
            CombinedIndexBuildItem combinedIndex,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqEnumBindingBuildItem> enumBindings,
            List<JjqPolyFamilyBuildItem> polyFamilyItems,
            List<JjqRestModelsBuildItem> restModelItems,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans,
            BuildProducer<JjqDirectReaderBuildItem> directReaders) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        List<String> mappingClassNames = new ArrayList<>();
        java.util.Map<String, String> compileTimeDirectReaderMappings = new java.util.LinkedHashMap<>();
        for (JjqMappedTypeBuildItem type : mappedTypes) {
            try {
                Class<?> mappingCls = cl.loadClass(type.getMappingClassName());
                mappingClassNames.add(type.getMappingClassName());
                // If jjq-mapper-processor already emitted an inline DirectReader
                // inside *_JqMapping, reuse it instead of generating duplicate
                // *_DirectReader / *_ListDirectReader / *_ArrayDirectReader bytecode.
                if (GeneratedMapping.class.isAssignableFrom(mappingCls)) {
                    // The processor emits an overriding directReader() only
                    // when it generated a compile-time DirectReader (issue
                    // #281): a declared-method check detects it without
                    // instantiating the mapping, which would trigger
                    // <clinit> of the mapping, its domain class, and the
                    // DIRECT_READER singleton's key/hash tables during
                    // augmentation — for every @JqMapped type, including
                    // those never used as request bodies.
                    if (hasDeclaredDirectReader(combinedIndex.getIndex(),
                            type.getMappingClassName(), mappingCls)) {
                        compileTimeDirectReaderMappings.put(
                                type.getClassName(), type.getMappingClassName());
                    }
                }
            } catch (ClassNotFoundException e) {
                // No generated mapping (processor did not run for this type):
                // leave it to the runtime reflection fallback instead of
                // failing the boot.
                LOG.warnf("jjq: generated mapping %s not found, type will use reflection-based mapping",
                        type.getMappingClassName());
            }
        }
        ProducerOptions options = mapperOptions(config);
        boolean customBridges = customBridgePresent(combinedIndex.getIndex(), cl);
        if (customBridges) {
            options = options.withGeneratedMappingsEnabled(false);
            // A custom bridge can change wire names, inclusion or create
            // semantics that the annotation processor never saw. Static
            // bakes would silently disagree with the runtime bridge, so the
            // reflective path (which sees every bridge) takes over (#295).
            LOG.debug("jjq: custom AnnotationBridge present, using reflective mapping");
            mappingClassNames.clear();
            compileTimeDirectReaderMappings.clear();
        }
        // Bridges: explicit modules first (load-bearing precedence), then
        // user ServiceLoader registrations.
        List<String> bridgeClassNames = activeBridgeClassNames(
                curateOutcome.getApplicationModel().getDependencies(), cl);
        List<AnnotationBridge> bridges = new ArrayList<>();
        if (!customBridges) {
            for (String name : bridgeClassNames) {
                try {
                    Class<?> cls = Class.forName(name, true, cl);
                    bridges.add((AnnotationBridge) cls.getDeclaredConstructor().newInstance());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("jjq: cannot instantiate annotation bridge " + name
                            + " — check the bridge module dependency or service registration", e);
                }
            }
        }
        java.util.Map<Class<?>, PolyConfig> polyFamilies = new java.util.LinkedHashMap<>();
        java.util.Map<Class<?>, KeyPolyConfig> keyFamilies = new java.util.LinkedHashMap<>();
        if (!customBridges) {
            for (JjqPolyFamilyBuildItem family : polyFamilyItems) {
                Class<?> base;
                try {
                    base = Class.forName(family.getClassName(), false, cl);
                } catch (ClassNotFoundException | LinkageError e) {
                    LOG.warnf("jjq: polymorphic family %s not found, type will use reflection-based mapping",
                            family.getClassName());
                    continue;
                }
                try {
                    KeyPolyConfig keys = KeyPolyMapping.resolveKeyConfig(base);
                    if (keys != null) {
                        keyFamilies.put(base, keys);
                        continue;
                    }
                    PolyConfig poly = PolyMapping.resolvePolyConfig(base, bridges);
                    if (poly != null) {
                        polyFamilies.put(base, poly);
                    }
                } catch (JqMapperException e) {
                    throw new IllegalStateException(
                            "jjq: invalid polymorphic family " + base.getName() + ": " + e.getMessage(), e);
                }
            }
        }
        List<String> enumBindingClassNames = enumBindings.stream()
                .map(JjqEnumBindingBuildItem::getBindingClassName)
                .toList();
        java.util.Map<Class<?>, String> directListReaders = new java.util.LinkedHashMap<>();
        java.util.Map<Class<?>, String> directArrayReaders = new java.util.LinkedHashMap<>();
        java.util.Set<String> reusedMappingDirectReaders = new java.util.LinkedHashSet<>();
        java.util.Map<String, Class<?>> reusedMappingListReaders = new java.util.LinkedHashMap<>();
        java.util.Map<String, Class<?>> reusedMappingArrayReaders = new java.util.LinkedHashMap<>();
        // The runtime disables direct readers whenever these flags are set;
        // generating them at build time would be dead bytecode (#295 review).
        boolean fastPathsPossible = !customBridges
                && !options.hasIntrospectionOverrides()
                && !options.acceptCaseInsensitiveEnums()
                && !options.failOnNullForPrimitives()
                && options.parseOptions().duplicatePolicy()
                        == ParseOptions.DuplicatePolicy.REJECT;
        boolean directReadersEnabled = config.directReaders() && fastPathsPossible;
        List<String> directReaderClassNames = generateDirectReaders(directReadersEnabled,
                restReplacement.enabled()
                        ? JjqRestModelsBuildItem.single(restModelItems) : null,
                combinedIndex.getIndex(), mappedTypes, bridges, config.failOnUnknownProperties(),
                new GeneratedBeanGizmo2Adaptor(generatedBeans), directReaders,
                directListReaders, directArrayReaders,
                compileTimeDirectReaderMappings, reusedMappingDirectReaders,
                reusedMappingListReaders, reusedMappingArrayReaders);
        generateMapperProducer(new GeneratedBeanGizmo2Adaptor(generatedBeans),
                mappingClassNames, options, bridgeClassNames, enumBindingClassNames,
                directReaderClassNames, directListReaders, directArrayReaders,
                reusedMappingDirectReaders, reusedMappingListReaders, reusedMappingArrayReaders,
                polyFamilies, keyFamilies,
                httpProblemPresent(curateOutcome.getApplicationModel().getDependencies()));
    }

    /**
     * Translate {@code quarkus.jjq.*} into the settings baked into the
     * generated producer (issue #295).
     *
     * @param config the build-time extension configuration
     * @return mapper options for the producer
     */
    static ProducerOptions mapperOptions(JjqBuildTimeConfig config) {
        java.time.ZoneId zone = null;
        if (config.timezone().isPresent() && !config.timezone().get().isBlank()) {
            String configured = config.timezone().get().trim();
            try {
                zone = java.time.ZoneId.of(configured);
            } catch (java.time.DateTimeException e) {
                throw new ConfigurationException(
                        "Invalid quarkus.jjq.timezone value '" + configured + "': " + e.getMessage(), e);
            }
        }
        ParseOptions parseOptions = config.duplicateKeyPolicy() == ParseOptions.DuplicatePolicy.REJECT
                ? ParseOptions.defaults()
                : ParseOptions.defaults().withDuplicatePolicy(config.duplicateKeyPolicy());
        return new ProducerOptions(config.failOnUnknownProperties(),
                config.serializationInclusion(), config.propertyNamingStrategy(), zone,
                config.writeDatesAsTimestamps(), config.prettyPrint(),
                config.acceptCaseInsensitiveEnums(), config.acceptCaseInsensitiveProperties(),
                config.readUnknownEnumValuesAsNull(), config.acceptSingleValueAsArray(),
                config.orderMapEntriesByKeys(), config.sortPropertiesAlphabetically(),
                config.wrapRootValue(), config.unwrapRootValue(),
                config.failOnNullForPrimitives(),
                config.failOnEmptyBeans(), true, config.defaultViewInclusion(), parseOptions);
    }

    /**
     * Whether the generated mapping class declares an overriding
     * {@code directReader()} (issue #281): the annotation processor emits
     * the override only when it generated a compile-time {@code DirectReader}
     * — non-eligible mappings inherit the null-returning default from
     * {@code GeneratedMapping}. Detected without instantiating or
     * initializing the class: Jandex first (the mapping is an application
     * class and indexed), falling back to a no-init {@code getDeclaredMethod}
     * when the index lacks it.
     */
    static boolean hasDeclaredDirectReader(IndexView index, String mappingClassName,
            Class<?> mappingCls) {
        return hasDeclaredMethod(index, mappingClassName, mappingCls, "directReader");
    }

    private static boolean hasDeclaredMethod(IndexView index, String className,
            Class<?> cls, String methodName) {
        org.jboss.jandex.ClassInfo info =
                index.getClassByName(DotName.createSimple(className));
        if (info != null) {
            return info.method(methodName) != null;
        }
        try {
            // No <clinit>: loading happened with initialize=false and
            // method lookup reads metadata only.
            return cls.getDeclaredMethod(methodName) != null;
        } catch (NoSuchMethodException | LinkageError e) {
            // Same defensive fallback as the previous instantiation check:
            // an unindexed mapping referencing a missing optional type in
            // a method signature reports no method, and build-time
            // generation still serves the type if eligible.
            return false;
        }
    }

    /**
     * Generate one direct reader per eligible request body type (issue #173),
     * skipping duplicate bytecode generation when the compile-time
     * {@code _JqMapping} already exposes an inline {@code directReader()}.
     * Schemas compile against a probe mapper with the application's bridges
     * and strictness, so generation sees exactly the runtime binding rules.
     * Ineligible types and generation guardrails skip with a warning and
     * keep the existing path; invalid mapping configuration also skips here
     * and keeps its established first-use failure instead of failing the
     * build for an endpoint that may never be called.
     *
     * @return generated reader class names, in discovery order
     */
    static List<String> generateDirectReaders(boolean directReadersEnabled, IndexView index,
            List<JjqMappedTypeBuildItem> mappedTypes, List<AnnotationBridge> bridges,
            boolean failOnUnknown, ClassOutput output,
            BuildProducer<JjqDirectReaderBuildItem> produced,
            java.util.Map<Class<?>, String> listReadersOut,
            java.util.Map<Class<?>, String> arrayReadersOut,
            java.util.Map<String, String> compileTimeDirectReaderMappings,
            java.util.Set<String> reusedMappingDirectReadersOut,
            java.util.Map<String, Class<?>> reusedMappingListReadersOut,
            java.util.Map<String, Class<?>> reusedMappingArrayReadersOut) {
        return generateDirectReaders(directReadersEnabled, null, index, mappedTypes, bridges,
                failOnUnknown, output, produced, listReadersOut, arrayReadersOut,
                compileTimeDirectReaderMappings, reusedMappingDirectReadersOut,
                reusedMappingListReadersOut, reusedMappingArrayReadersOut);
    }

    static List<String> generateDirectReaders(boolean directReadersEnabled,
            RestModelDiscovery.Result restModels, IndexView index,
            List<JjqMappedTypeBuildItem> mappedTypes, List<AnnotationBridge> bridges,
            boolean failOnUnknown, ClassOutput output,
            BuildProducer<JjqDirectReaderBuildItem> produced,
            java.util.Map<Class<?>, String> listReadersOut,
            java.util.Map<Class<?>, String> arrayReadersOut,
            java.util.Map<String, String> compileTimeDirectReaderMappings,
            java.util.Set<String> reusedMappingDirectReadersOut,
            java.util.Map<String, Class<?>> reusedMappingListReadersOut,
            java.util.Map<String, Class<?>> reusedMappingArrayReadersOut) {
        List<String> readers = new ArrayList<>();
        if (!directReadersEnabled) return readers;
        Set<String> mapped = new LinkedHashSet<>();
        for (JjqMappedTypeBuildItem type : mappedTypes) mapped.add(type.getClassName());
        // One pass over the body-carrying HTTP methods classifies every
        // request parameter (issue #280): direct bodies, List<X> elements,
        // and X[] elements — previously three separate full index scans.
        RequestTypes requestTypes = requestClassNames(index, mapped);
        // Element readers serve direct, list and array requests alike (a
        // list/array reader drives its element reader per element).
        Set<String> listRequests = requestTypes.listElements();
        Set<String> arrayRequests = requestTypes.arrayElements();
        Set<String> requests = new LinkedHashSet<>(requestTypes.bodies());
        if (restModels != null) {
            requests.addAll(restModels.readBodyTypes());
            listRequests.addAll(restModels.readListElementTypes());
            arrayRequests.addAll(restModels.readArrayElementTypes());
        }
        requests.addAll(listRequests);
        requests.addAll(arrayRequests);
        if (requests.isEmpty()) return readers;
        JqMapper.Builder probe = JqMapper.builder().failOnUnknownProperties(failOnUnknown);
        for (AnnotationBridge bridge : bridges) probe.bridge(bridge);
        JqMapper probeMapper = probe.build();
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        // Reader classes already emitted this run (request types and
        // nested helpers share the deterministic name scheme) plus the
        // ones that failed: a helper failure cascades to every parent.
        Set<String> generated = new LinkedHashSet<>();
        Set<String> failed = new LinkedHashSet<>();
        for (String className : requests) {
            Class<?> type;
            try {
                type = Class.forName(className, false, cl);
            } catch (ClassNotFoundException | LinkageError e) {
                LOG.warnf("jjq: request type %s not found, keeping the existing path", className);
                continue;
            }
            BindingSchema schema;
            try {
                schema = probeMapper.bindingSchemaFor(type);
            } catch (JqMapperException e) {
                // Invalid mapping configuration: keep the established
                // first-use failure instead of failing the build here.
                LOG.warnf("jjq: no direct reader for %s (%s), keeping the existing path",
                        className, e.getMessage());
                continue;
            }
            if (!schema.eligibleForDirectReader()) continue;
            // Reuse the compile-time DirectReader already emitted inside
            // *_JqMapping instead of emitting duplicate bytecode classes.
            String compileTimeMapping = compileTimeDirectReaderMappings.get(className);
            if (compileTimeMapping != null) {
                reusedMappingDirectReadersOut.add(compileTimeMapping);
                produced.produce(new JjqDirectReaderBuildItem(className, compileTimeMapping));
                if (listRequests.contains(className)) {
                    reusedMappingListReadersOut.put(compileTimeMapping, type);
                }
                if (arrayRequests.contains(className)) {
                    reusedMappingArrayReadersOut.put(compileTimeMapping, type);
                }
                continue;
            }
            // Nested helper readers first: an eligible schema's RECORD
            // fields are recursively eligible, and every helper's reader
            // class must exist before a parent reader can instantiate it.
            // Helpers are not registered as single-type readers unless the
            // type is itself a request body.
            boolean helpersOk = true;
            for (Class<?> helper : nestedHelperTypes(type, schema, probeMapper)) {
                String helperReader = directReaderClassNameFor(helper.getName());
                if (generated.contains(helperReader) || failed.contains(helperReader)) {
                    if (failed.contains(helperReader)) helpersOk = false;
                    continue;
                }
                try {
                    generateDirectReader(output, helper, probeMapper.bindingSchemaFor(helper));
                } catch (IllegalArgumentException e) {
                    failed.add(helperReader);
                    LOG.warnf("jjq: %s, nested field of %s keeps the existing path",
                            e.getMessage(), className);
                    helpersOk = false;
                    break;
                }
                generated.add(helperReader);
            }
            if (!helpersOk) continue;
            String reader = directReaderClassNameFor(className);
            try {
                if (!generated.contains(reader)) {
                    generateDirectReader(output, type, schema);
                }
            } catch (IllegalArgumentException e) {
                LOG.warnf("jjq: %s, type will use the existing path", e.getMessage());
                continue;
            }
            generated.add(reader);
            readers.add(reader);
            produced.produce(new JjqDirectReaderBuildItem(className, reader));
            if (listRequests.contains(className)) {
                String listReader = directListReaderClassNameFor(className);
                generateDirectListReader(output, type, reader);
                listReadersOut.put(type, listReader);
            }
            if (arrayRequests.contains(className)) {
                String arrayReader = directArrayReaderClassNameFor(className);
                generateDirectArrayReader(output, type, reader);
                arrayReadersOut.put(type, arrayReader);
            }
        }
        return readers;
    }

    /**
     * Transitive closure of a type's nested-direct RECORD field types, in
     * discovery order: each helper's reader must be generated for the
     * parent's reader to instantiate it. Eligibility already verified the
     * whole closure recursively and cut cycles, so this walk terminates;
     * the visited set is belt-and-braces for schema drift.
     */
    static List<Class<?>> nestedHelperTypes(Class<?> owner, BindingSchema schema,
            JqMapper probeMapper) {
        List<Class<?>> order = new ArrayList<>();
        collectNestedHelpers(schema, probeMapper, new LinkedHashSet<>(Set.of(owner)), order);
        return order;
    }
    private static void collectNestedHelpers(BindingSchema schema, JqMapper probeMapper,
            Set<Class<?>> visited, List<Class<?>> order) {
        for (BindingSchema.Field field : schema.fields()) {
            // The helper closure covers every record class a field's reader
            // needs: record fields, collection elements, Optional inners.
            Class<?> nested = recordHelperTypeFor(field);
            if (nested == null || !visited.add(nested)) continue;
            order.add(nested);
            // Eligible by construction (the owner's compile verified it),
            // so this recursion cannot throw or loop.
            collectNestedHelpers(probeMapper.bindingSchemaFor(nested), probeMapper, visited, order);
        }
    }

    /**
     * Emit the mapper producer: a {@code @Singleton} bean whose
     * {@code @Produces @Singleton} method builds the application mapper
     * with direct {@code new} calls only. Every class referenced here was
     * verified loadable above, so the generated bytecode never touches
     * {@code Class.forName} or reflective construction on any path.
     *
     * @param output                  where the generated class bytes go
     * @param mappingClassNames       generated {@code _JqMapping} classes present on the classpath
     * @param failOnUnknownProperties mapper strictness flag, baked in as a constant
     * @param bridgeClassNames        {@code AnnotationBridge} implementations to construct directly
     * @param enumBindingClassNames   generated {@code _EnumBinding} classes to register directly
     * @param directReaderClassNames  generated {@code _DirectReader} classes to register directly
     * @param directListReaders       element type to generated {@code _ListDirectReader}
     * @param directArrayReaders      element type to generated {@code _ArrayDirectReader}
     * @param polyFamilies            discriminator family bases to dispatch tables (discovery order)
     * @param keyFamilies             key-presence family bases to dispatch tables (discovery order)
     * @param alwaysProblemDetails    whether the http-problem extension owns error rendering
     */
    static void generateMapperProducer(ClassOutput output, List<String> mappingClassNames,
            boolean failOnUnknownProperties, List<String> bridgeClassNames, List<String> enumBindingClassNames,
            List<String> directReaderClassNames, java.util.Map<Class<?>, String> directListReaders,
            java.util.Map<Class<?>, String> directArrayReaders,
            java.util.Map<Class<?>, PolyConfig> polyFamilies, java.util.Map<Class<?>, KeyPolyConfig> keyFamilies,
            boolean alwaysProblemDetails) {
        generateMapperProducer(output, mappingClassNames,
                ProducerOptions.defaults(failOnUnknownProperties), bridgeClassNames,
                enumBindingClassNames, directReaderClassNames, directListReaders, directArrayReaders,
                java.util.Set.of(), java.util.Map.of(), java.util.Map.of(),
                polyFamilies, keyFamilies, alwaysProblemDetails);
    }

    static void generateMapperProducer(ClassOutput output, List<String> mappingClassNames,
            boolean failOnUnknownProperties, List<String> bridgeClassNames, List<String> enumBindingClassNames,
            List<String> directReaderClassNames, java.util.Map<Class<?>, String> directListReaders,
            java.util.Map<Class<?>, String> directArrayReaders,
            java.util.Set<String> reusedMappingDirectReaders,
            java.util.Map<String, Class<?>> reusedMappingListReaders,
            java.util.Map<String, Class<?>> reusedMappingArrayReaders,
            java.util.Map<Class<?>, PolyConfig> polyFamilies, java.util.Map<Class<?>, KeyPolyConfig> keyFamilies,
            boolean alwaysProblemDetails) {
        generateMapperProducer(output, mappingClassNames,
                ProducerOptions.defaults(failOnUnknownProperties), bridgeClassNames,
                enumBindingClassNames, directReaderClassNames, directListReaders, directArrayReaders,
                reusedMappingDirectReaders, reusedMappingListReaders, reusedMappingArrayReaders,
                polyFamilies, keyFamilies, alwaysProblemDetails);
    }

    static void generateMapperProducer(ClassOutput output, List<String> mappingClassNames,
            ProducerOptions options, List<String> bridgeClassNames, List<String> enumBindingClassNames,
            List<String> directReaderClassNames, java.util.Map<Class<?>, String> directListReaders,
            java.util.Map<Class<?>, String> directArrayReaders,
            java.util.Set<String> reusedMappingDirectReaders,
            java.util.Map<String, Class<?>> reusedMappingListReaders,
            java.util.Map<String, Class<?>> reusedMappingArrayReaders,
            java.util.Map<Class<?>, PolyConfig> polyFamilies, java.util.Map<Class<?>, KeyPolyConfig> keyFamilies,
            boolean alwaysProblemDetails) {
        Gizmo gizmo = Gizmo.create(output).withDebugInfo(false).withParameters(false);
        gizmo.class_(PRODUCER_CLASS, cc -> {
            cc.defaultConstructor();
            cc.addAnnotation(Singleton.class);
            cc.method("produceMapper", mc -> {
                mc.returning(JqMapper.class);
                mc.addAnnotation(jakarta.enterprise.inject.Produces.class);
                mc.addAnnotation(Singleton.class);
                mc.addAnnotation(io.quarkus.runtime.Startup.class);
                // A user-supplied @Produces @Singleton JqMapper disables this
                // producer instead of causing an ambiguous resolution (#295).
                // CDI 5 replaced Quarkus's @DefaultBean with @Reserve, which
                // must carry an explicit @Priority to stay enabled.
                mc.addAnnotation(jakarta.enterprise.inject.Reserve.class);
                mc.addAnnotation(jakarta.annotation.Priority.class, annotation -> annotation.add("value", 0));
                io.quarkus.gizmo2.Var customizers = mc.parameter("customizers",
                        GenericType.of(Instance.class,
                                List.of(TypeArgument.of(JqMapperCustomizer.class))));
                io.quarkus.gizmo2.Var cdiBridges = mc.parameter("annotationBridges",
                        GenericType.of(Instance.class,
                                List.of(TypeArgument.of(AnnotationBridge.class))));
                mc.body(bc -> {
                    LocalVar builder = bc.localVar("builder", bc.invokeStatic(
                            MethodDesc.of(JqMapper.class, "builder", JqMapper.Builder.class)));
                    emitProducerConfig(bc, builder, options);
                    for (String bridge : bridgeClassNames) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "bridge",
                                        JqMapper.Builder.class, AnnotationBridge.class),
                                builder, bc.new_(java.lang.constant.ClassDesc.of(bridge))));
                    }
                    int reusedIdx = 0;
                    for (String mapping : mappingClassNames) {
                        boolean reuseDr = reusedMappingDirectReaders.contains(mapping);
                        Class<?> listElem = reusedMappingListReaders.get(mapping);
                        Class<?> arrayElem = reusedMappingArrayReaders.get(mapping);
                        if (!reuseDr && listElem == null && arrayElem == null) {
                            bc.set(builder, bc.invokeVirtual(
                                    MethodDesc.of(JqMapper.Builder.class, "register",
                                            JqMapper.Builder.class, GeneratedMapping.class),
                                    builder, bc.new_(java.lang.constant.ClassDesc.of(mapping))));
                            continue;
                        }
                        int idx = reusedIdx++;
                        LocalVar mappingVar = bc.localVar("m" + idx,
                                bc.new_(java.lang.constant.ClassDesc.of(mapping)));
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "register",
                                        JqMapper.Builder.class, GeneratedMapping.class),
                                builder, mappingVar));
                        LocalVar drVar = bc.localVar("dr" + idx, bc.invokeVirtual(
                                MethodDesc.of(GeneratedMapping.class, "directReader", DirectReader.class),
                                mappingVar));
                        if (reuseDr) {
                            bc.set(builder, bc.invokeVirtual(
                                    MethodDesc.of(JqMapper.Builder.class, "registerDirectReader",
                                            JqMapper.Builder.class, DirectReader.class),
                                    builder, drVar));
                        }
                        if (listElem != null) {
                            bc.set(builder, bc.invokeVirtual(
                                    MethodDesc.of(JqMapper.Builder.class, "registerDirectListReader",
                                            JqMapper.Builder.class, Class.class, DirectReader.class),
                                    builder, Const.of(listElem),
                                    bc.invokeStatic(MethodDesc.of(DirectReader.class, "listOf",
                                            DirectReader.class, DirectReader.class), drVar)));
                        }
                        if (arrayElem != null) {
                            bc.set(builder, bc.invokeVirtual(
                                    MethodDesc.of(JqMapper.Builder.class, "registerDirectArrayReader",
                                            JqMapper.Builder.class, Class.class, DirectReader.class),
                                    builder, Const.of(arrayElem),
                                    bc.invokeStatic(MethodDesc.of(DirectReader.class, "arrayOf",
                                            DirectReader.class, Class.class, DirectReader.class),
                                            Const.of(arrayElem), drVar)));
                        }
                    }
                    for (String binding : enumBindingClassNames) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerEnum",
                                        JqMapper.Builder.class, EnumBinding.class),
                                builder, bc.new_(java.lang.constant.ClassDesc.of(binding))));
                    }
                    for (String reader : directReaderClassNames) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerDirectReader",
                                        JqMapper.Builder.class, DirectReader.class),
                                builder, bc.new_(java.lang.constant.ClassDesc.of(reader))));
                    }
                    for (var listReader : directListReaders.entrySet()) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerDirectListReader",
                                        JqMapper.Builder.class, Class.class, DirectReader.class),
                                builder, Const.of(listReader.getKey()),
                                bc.new_(java.lang.constant.ClassDesc.of(listReader.getValue()))));
                    }
                    for (var arrayReader : directArrayReaders.entrySet()) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerDirectArrayReader",
                                        JqMapper.Builder.class, Class.class, DirectReader.class),
                                builder, Const.of(arrayReader.getKey()),
                                bc.new_(java.lang.constant.ClassDesc.of(arrayReader.getValue()))));
                    }
                    for (var poly : polyFamilies.entrySet()) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerPoly",
                                        JqMapper.Builder.class, Class.class, PolyConfig.class),
                                builder, Const.of(poly.getKey()), emitPolyConfig(bc, poly.getValue())));
                    }
                    for (var keys : keyFamilies.entrySet()) {
                        bc.set(builder, bc.invokeVirtual(
                                MethodDesc.of(JqMapper.Builder.class, "registerKeys",
                                        JqMapper.Builder.class, Class.class, KeyPolyConfig.class),
                                builder, Const.of(keys.getKey()), emitKeyConfig(bc, keys.getValue())));
                    }
                    // User-provided bridge beans, then customizers. Config is
                    // already applied, so a customizer can override it (#295).
                    bc.invokeStatic(MethodDesc.of(JjqMapperCustomizers.class, "registerBridges",
                            void.class, JqMapper.Builder.class, Instance.class, List.class),
                            builder, cdiBridges,
                            emitListOf(bc, bridgeClassNames.stream()
                                    .map(name -> (Expr) Const.of(name)).toList()));
                    bc.invokeStatic(MethodDesc.of(JjqMapperCustomizers.class, "apply",
                            void.class, JqMapper.Builder.class, Instance.class),
                            builder, customizers);
                    bc.return_(bc.invokeVirtual(
                            MethodDesc.of(JqMapper.Builder.class, "build", JqMapper.class), builder));
                });
            });
            cc.method("produceProblemPolicy", mc -> {
                mc.returning(JqProblemPolicy.class);
                mc.addAnnotation(jakarta.enterprise.inject.Produces.class);
                mc.addAnnotation(Singleton.class);
                mc.body(bc -> bc.return_(bc.new_(JqProblemPolicy.class,
                        List.of(Const.of(alwaysProblemDetails)))));
            });
        });
    }

    /**
     * Bake {@code quarkus.jjq.*} settings into the producer body
     * (issue #295). Enum constants are read as static fields and
     * {@link ParseOptions} is built from its immutable factory methods, so
     * the generated class still avoids reflection.
     *
     * @param bc      the producer method body
     * @param builder the builder local variable
     * @param options the resolved mapper settings
     */
    private static void emitProducerConfig(BlockCreator bc, LocalVar builder,
            ProducerOptions options) {
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "failOnUnknownProperties",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.failOnUnknownProperties())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "inclusion",
                        JqMapper.Builder.class, JqInclude.Include.class),
                builder, bc.getStaticField(FieldDesc.of(JqInclude.Include.class,
                        options.serializationInclusion().name()))));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "namingStrategy",
                        JqMapper.Builder.class, JqNaming.Strategy.class),
                builder, bc.getStaticField(FieldDesc.of(JqNaming.Strategy.class,
                        options.propertyNamingStrategy().name()))));
        Expr zone = options.defaultTimeZone() == null
                ? Const.ofNull(java.time.ZoneId.class)
                : bc.invokeStatic(MethodDesc.of(java.time.ZoneId.class, "of",
                        java.time.ZoneId.class, String.class),
                        Const.of(options.defaultTimeZone().getId()));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "defaultTimeZone",
                        JqMapper.Builder.class, java.time.ZoneId.class),
                builder, zone));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "writeDatesAsTimestamps",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.writeDatesAsTimestamps())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "prettyPrint",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.prettyPrint())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "acceptCaseInsensitiveEnums",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.acceptCaseInsensitiveEnums())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "acceptCaseInsensitiveProperties",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.acceptCaseInsensitiveProperties())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "readUnknownEnumValuesAsNull",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.readUnknownEnumValuesAsNull())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "acceptSingleValueAsArray",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.acceptSingleValueAsArray())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "orderMapEntriesByKeys",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.orderMapEntriesByKeys())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "sortPropertiesAlphabetically",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.sortPropertiesAlphabetically())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "wrapRootValue",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.wrapRootValue())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "unwrapRootValue",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.unwrapRootValue())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "failOnNullForPrimitives",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.failOnNullForPrimitives())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "failOnEmptyBeans",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.failOnEmptyBeans())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "generatedMappingsEnabled",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.generatedMappingsEnabled())));
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "defaultViewInclusion",
                        JqMapper.Builder.class, boolean.class),
                builder, Const.of(options.defaultViewInclusion())));
        Expr defaults = bc.invokeStatic(MethodDesc.of(ParseOptions.class, "defaults",
                ParseOptions.class));
        Expr parseOptions;
        if (options.parseOptions().duplicatePolicy()
                == ParseOptions.DuplicatePolicy.REJECT) {
            parseOptions = defaults;
        } else {
            parseOptions = bc.invokeVirtual(
                    MethodDesc.of(ParseOptions.class, "withDuplicatePolicy",
                            ParseOptions.class, ParseOptions.DuplicatePolicy.class),
                    defaults, bc.getStaticField(FieldDesc.of(ParseOptions.DuplicatePolicy.class,
                            options.parseOptions().duplicatePolicy().name())));
        }
        bc.set(builder, bc.invokeVirtual(
                MethodDesc.of(JqMapper.Builder.class, "parseOptions",
                        JqMapper.Builder.class, ParseOptions.class),
                builder, parseOptions));
    }

    /**
     * Emit a {@code Map.ofEntries(Map.entry(...), ...)} call. Unlike the
     * fixed-arity {@code Map.of} overloads this has no ten-entry ceiling
     * (issue #287).
     */
    private static Expr emitMapOf(BlockCreator bc, List<Expr> keyValuePairs) {
        List<Expr> entries = new ArrayList<>();
        for (int i = 0; i < keyValuePairs.size(); i += 2) {
            entries.add(bc.invokeStatic(MethodDesc.of(java.util.Map.class, "entry",
                    java.util.Map.Entry.class, Object.class, Object.class),
                    keyValuePairs.get(i), keyValuePairs.get(i + 1)));
        }
        Expr array = bc.newArray(java.util.Map.Entry.class, entries);
        return bc.invokeStatic(MethodDesc.of(java.util.Map.class, "ofEntries",
                java.util.Map.class, java.util.Map.Entry[].class), array);
    }

    /**
     * Emit a varargs {@code List.of(E...)} call, which also has no
     * ten-element ceiling (issue #287).
     */
    private static Expr emitListOf(BlockCreator bc, List<Expr> elements) {
        Expr array = bc.newArray(Object.class, elements);
        return bc.invokeStatic(MethodDesc.of(java.util.List.class, "of",
                java.util.List.class, Object[].class), array);
    }

    /**
     * Emit a {@code new PolyConfig(property, Map.ofEntries(...), existing)}
     * expression. Wire entries ride as string and class literals: direct
     * linkage, no reflective lookup, and the subtype classes stay reachable
     * in native.
     */
    private static Expr emitPolyConfig(BlockCreator bc, PolyConfig config) {
        // Ordered construction (issue #293 review): parallel arrays keep the
        // declaration order, so the first wire name per subtype is the
        // serialization discriminator.
        List<Expr> wires = new ArrayList<>();
        List<Expr> types = new ArrayList<>();
        for (var entry : config.subtypes().entrySet()) {
            wires.add(Const.of(entry.getKey()));
            types.add(Const.of(entry.getValue()));
        }
        return bc.invokeStatic(MethodDesc.of(PolyConfig.class, "ofOrdered",
                PolyConfig.class, String.class, String[].class, Class[].class, boolean.class),
                Const.of(config.property()),
                bc.newArray(String.class, wires),
                bc.newArray(Class.class, types),
                Const.of(config.existingProperty()));
    }

    /**
     * Emit a {@code new KeyPolyConfig(List.of(new KeyRule(...)), default)}
     * expression. A missing default emits a typed null.
     */
    private static Expr emitKeyConfig(BlockCreator bc, KeyPolyConfig config) {
        List<Expr> ruleExprs = new ArrayList<>();
        for (var rule : config.rules()) {
            ruleExprs.add(bc.new_(KeyPolyConfig.KeyRule.class,
                    List.of(Const.of(rule.key()), Const.of(rule.subtype()))));
        }
        Expr list = emitListOf(bc, ruleExprs);
        Expr def = config.defaultSubtype() == null
                ? Const.ofNull(Class.class)
                : Const.of(config.defaultSubtype());
        return bc.new_(KeyPolyConfig.class, List.of(list, def));
    }

    @BuildStep
    void registerRestProviders(Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans,
            BuildProducer<MessageBodyReaderBuildItem> additionalReaders,
            BuildProducer<MessageBodyWriterBuildItem> additionalWriters,
            BuildProducer<ParamConverterBuildItem> paramConverters,
            BuildProducer<ExceptionMapperBuildItem> exceptionMappers) {
        if (capabilities.isMissing(Capability.REST)) {
            return;
        }
        // Providers from dependency jars are outside application scanning,
        // so register them as beans explicitly (this is what carries the
        // injected shared mapper to the serving instances); the serialiser
        // entries below need explicit registration for the same reason.
        additionalBeans.produce(AdditionalBeanBuildItem.builder()
                .addBeanClasses(List.of(BODY_PROVIDER_CLASSES))
                .setDefaultScope(SINGLETON)
                .setUnremovable()
                .build());
        // Priority ordering in Quarkus REST mirrors Jakarta REST filters:
        // ResourceReaderComparator sorts ASCENDING (lower wins), whereas
        // ResourceWriterComparator sorts DESCENDING (higher wins). Placing
        // jjq ahead of Priorities.USER (5000) lets @JqMapped types win over
        // catch-all builtin JSON engines (JSON-B/Jackson) while keeping
        // builtin=true so explicit user @Providers still take precedence.
        additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                JjqServerMessageBodyReader.class.getName(), Object.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER - 100)
                .setRuntimeType(RuntimeType.SERVER)
                .build());
        additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                JjqServerMessageBodyWriter.class.getName(),
                Object.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER + 100)
                .setRuntimeType(RuntimeType.SERVER)
                .build());
        additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                JjqValueServerMessageBodyReader.class.getName(), JqValue.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER - 100)
                .setRuntimeType(RuntimeType.SERVER)
                .build());
        additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                JjqValueServerMessageBodyWriter.class.getName(), JqValue.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER + 100)
                .setRuntimeType(RuntimeType.SERVER)
                .build());
        paramConverters.produce(new ParamConverterBuildItem(
                JqValueParamConverterProvider.class.getName(), Priorities.USER, true));
        // Scoped to JqBadRequestException only: request-driven rejections
        // render as 400 here, everything else keeps container defaults.
        exceptionMappers.produce(new ExceptionMapperBuildItem(
                JqBadRequestExceptionMapper.class.getName(),
                JqBadRequestException.class.getName(), Priorities.USER, true));
        // Engine-free problem rendering (issue #176): only when http-problem
        // is present and no JSON engine can serve it instead. The writer
        // class is named, never loaded, so engine-backed applications are
        // untouched.
        if (problemWriterWanted(curateOutcome.getApplicationModel().getDependencies())) {
            additionalBeans.produce(AdditionalBeanBuildItem.builder()
                    .addBeanClasses(List.of(
                            io.hyperfoil.tools.jjq.jakarta.JqProblemWriter.class.getName()))
                    .setDefaultScope(SINGLETON)
                    .setUnremovable()
                    .build());
            additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                    io.hyperfoil.tools.jjq.jakarta.JqProblemWriter.class.getName(), HTTP_PROBLEM_CLASS)
                    .setMediaTypeStrings(List.of(PROBLEM_JSON))
                    .setBuiltin(true)
                    .setRuntimeType(RuntimeType.SERVER)
                    .build());
        }
    }

    /**
     * Whether a Quarkus REST Client runtime is present: MicroProfile REST
     * Client ({@code quarkus-rest-client}) carries a capability, while the
     * lower-level Jakarta client ({@code quarkus-rest-client-jaxrs}) is
     * detected by artifact coordinates.
     */
    static boolean restClientPresent(Capabilities capabilities,
            Collection<ResolvedDependency> dependencies) {
        return capabilities.isPresent(Capability.REST_CLIENT_REACTIVE)
                || capabilities.isPresent(Capability.REST_CLIENT)
                || dependencies.stream().anyMatch(d -> d.getGroupId().equals("io.quarkus")
                        && "quarkus-rest-client-jaxrs".equals(d.getArtifactId()));
    }

    @BuildStep
    void registerRestClientProviders(Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans,
            BuildProducer<MessageBodyReaderBuildItem> additionalReaders,
            BuildProducer<MessageBodyWriterBuildItem> additionalWriters,
            BuildProducer<ParamConverterBuildItem> paramConverters) {
        if (!restClientPresent(capabilities, curateOutcome.getApplicationModel().getDependencies())) {
            return;
        }
        List<String> clientBeans = new ArrayList<>(List.of(CLIENT_BODY_PROVIDER_CLASSES));
        if (capabilities.isMissing(Capability.REST)) {
            // Client-only applications never run registerRestProviders, and
            // jjq-jakarta classes are outside application scanning, so the
            // param converter needs an explicit bean registration here
            // (issue #296 review).
            clientBeans.add(JqValueParamConverterProvider.class.getName());
        }
        additionalBeans.produce(AdditionalBeanBuildItem.builder()
                .addBeanClasses(clientBeans)
                .setDefaultScope(SINGLETON)
                .setUnremovable()
                .build());
        // Same priority convention as server providers (ClientSerialisers
        // inherits Serialisers' comparators: readers ascending, writers
        // descending) so jjq wins over catch-all client providers while
        // keeping builtin=true so explicit user @Providers take precedence.
        additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                CLIENT_MAPPED_READER, Object.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER - 100)
                .setRuntimeType(RuntimeType.CLIENT)
                .build());
        additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                CLIENT_MAPPED_WRITER, Object.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER + 100)
                .setRuntimeType(RuntimeType.CLIENT)
                .build());
        additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                CLIENT_VALUE_READER, JqValue.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER - 100)
                .setRuntimeType(RuntimeType.CLIENT)
                .build());
        additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                CLIENT_VALUE_WRITER, JqValue.class.getName())
                .setMediaTypeStrings(JSON_MEDIA_TYPES)
                .setBuiltin(true)
                .setPriority(Priorities.USER + 100)
                .setRuntimeType(RuntimeType.CLIENT)
                .build());
        if (capabilities.isMissing(Capability.REST)) {
            // Client-only applications never run registerRestProviders, but
            // @QueryParam/@HeaderParam JqValue conversion needs the converter
            // on the client side too (issue #296). When the server extension
            // is present it already registers it.
            paramConverters.produce(new ParamConverterBuildItem(
                    JqValueParamConverterProvider.class.getName(), Priorities.USER, true));
        }
    }

    /**
     * Build-time report of JSON endpoints jjq serves vs declines (issues
     * #198, #325): turns the silent container-default fallback into log lines.
     * Warn-only by design — this step never fails the build, and stays silent
     * when the application has no {@link Capability#REST}. Consuming the
     * mapped-type and poly-family lists orders it after discovery.
     *
     * <p>Anchored via {@code @Produce(MainClassBuildItem.class)} because
     * {@link JjqEndpointReportBuildItem} is otherwise only consumed by the
     * dev-only {@code devUiCard} step, which would cause Quarkus to prune this
     * step in test, package, and native builds.</p>
     *
     * <p>When {@code rest-replacement} is off because a JSON-B REST extension
     * ({@code quarkus-rest-jsonb}) is present, endpoints not handled by
     * {@code JqMapper} are served by {@code jjq-jsonb} rather than falling back
     * to {@code toString()}, so they are summarized as delegated to JSON-B and
     * detailed at {@code DEBUG} instead of emitting false-alarm warnings.</p>
     */
    @BuildStep
    @Produce(MainClassBuildItem.class)
    void reportJsonEndpoints(JjqRestReplacementBuildItem restReplacement,
            Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome,
            CombinedIndexBuildItem combinedIndex,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            BuildProducer<JjqEndpointReportBuildItem> report) {
        if (capabilities.isMissing(Capability.REST)) {
            return;
        }
        List<EndpointReport.Entry> entries =
                EndpointReport.endpointReportEntries(combinedIndex.getIndex(), restReplacement.enabled());
        report.produce(new JjqEndpointReportBuildItem(entries));
        long served = entries.stream().filter(e -> e.verdict() == EndpointReport.Verdict.SERVED).count();
        long declined = entries.stream().filter(e -> e.verdict() == EndpointReport.Verdict.DECLINED).count();
        long unknown = entries.stream().filter(e -> e.verdict() == EndpointReport.Verdict.UNKNOWN).count();
        boolean jsonbDelegated = !restReplacement.enabled()
                && jsonEnginePresent(curateOutcome.getApplicationModel().getDependencies());
        if (jsonbDelegated) {
            LOG.infof("jjq: JSON endpoints: %d served by JqMapper, %d delegated to JSON-B, "
                    + "%d unverifiable (%d mapped types, %d polymorphic families)",
                    served, declined, unknown, mappedTypes.size(), polyFamilies.size());
        } else {
            LOG.infof("jjq: JSON endpoints: %d served, %d declined to container default, "
                    + "%d unverifiable (%d mapped types, %d polymorphic families)",
                    served, declined, unknown, mappedTypes.size(), polyFamilies.size());
        }
        for (EndpointReport.Entry entry : entries) {
            if (entry.verdict() == EndpointReport.Verdict.DECLINED) {
                if (jsonbDelegated) {
                    LOG.debugf("jjq: %s %s %s %s delegated to JSON-B (%s)",
                            entry.httpMethod(), entry.path(), entry.direction(),
                            entry.javaType(), entry.reason());
                } else {
                    LOG.warnf("jjq: %s %s %s %s declined to container default (%s)",
                            entry.httpMethod(), entry.path(), entry.direction(),
                            entry.javaType(), entry.reason());
                }
            } else if (entry.verdict() == EndpointReport.Verdict.UNKNOWN) {
                LOG.infof("jjq: %s %s %s %s unverifiable (%s)",
                        entry.httpMethod(), entry.path(), entry.direction(),
                        entry.javaType(), entry.reason());
            }
        }
    }

    @BuildStep
    void registerOpenApiSchemaFilter(Capabilities capabilities,
            CombinedIndexBuildItem combinedIndex, JjqBuildTimeConfig config,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqRestModelsBuildItem> restModelItems,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            BuildProducer<AddToOpenAPIDefinitionBuildItem> filters) {
        if (capabilities.isMissing(Capability.SMALLRYE_OPENAPI)) {
            return;
        }
        IndexView index = combinedIndex.getIndex();
        Map<String, JjqOpenApiFilter.Type> types = new LinkedHashMap<>();
        Set<String> patched = new LinkedHashSet<>();
        for (JjqMappedTypeBuildItem mapped : mappedTypes) {
            ClassInfo clazz = index.getClassByName(DotName.createSimple(mapped.getClassName()));
            if (clazz == null || !patched.add(clazz.name().toString())) continue;
            types.put(clazz.name().toString(), openApiType(clazz, index, config));
        }
        // REST models are handled by jjq only while rest-replacement is on,
        // and may carry native annotations without @JqMapped. The build item
        // serves an empty result when replacement is off.
        for (String className : JjqRestModelsBuildItem.single(restModelItems).allModelTypes()) {
            if (!patched.add(className)) continue;
            ClassInfo clazz = index.getClassByName(DotName.createSimple(className));
            if (clazz == null) continue;
            types.put(className, openApiType(clazz, index, config));
        }
        for (JjqPolyFamilyBuildItem family : polyFamilies) {
            ClassInfo clazz = index.getClassByName(DotName.createSimple(family.getClassName()));
            if (clazz == null) continue;
            OpenApiPoly openApiPoly = openApiPoly(clazz, index);
            if (openApiPoly == null) continue;
            // SmallRye only scans endpoint-referenced types; add every
            // permitted subtype so the oneOf refs resolve.
            for (String subtypeClass : openApiPoly.subtypeClasses()) {
                if (!patched.add(subtypeClass)) continue;
                ClassInfo subtype = index.getClassByName(DotName.createSimple(subtypeClass));
                if (subtype != null) {
                    types.put(subtypeClass, openApiType(subtype, index, config));
                }
            }
            String className = clazz.name().toString();
            JjqOpenApiFilter.Type existing = types.get(className);
            types.put(className, new JjqOpenApiFilter.Type(
                    existing != null ? existing.schemaName() : openApiSchemaName(clazz),
                    existing != null ? existing.properties() : Map.of(),
                    existing != null ? existing.required() : List.of(),
                    openApiPoly.poly()));
        }
        if (!types.isEmpty()) {
            filters.produce(new AddToOpenAPIDefinitionBuildItem(new JjqOpenApiFilter(types)));
        }
    }

    private static JjqOpenApiFilter.Type openApiType(ClassInfo clazz, IndexView index,
            JjqBuildTimeConfig config) {
        JqNaming.Strategy strategy = config.propertyNamingStrategy();
        AnnotationInstance naming = inheritedClassAnnotation(clazz, index, JQ_NAMING);
        if (naming != null && naming.value() != null) {
            strategy = JqNaming.Strategy.valueOf(naming.value().asEnum());
        }
        Map<String, JjqOpenApiFilter.Property> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        Set<String> seenFields = new LinkedHashSet<>();
        // Mirror ClassMapping: subclass first, a subclass field shadows an
        // inherited one, and static/synthetic/transient fields never bind.
        for (ClassInfo level = clazz; level != null
                && !level.name().equals(DotName.OBJECT_NAME); level = superClass(index, level)) {
            for (FieldInfo field : level.fields()) {
                if (Modifier.isStatic(field.flags()) || field.isSynthetic()
                        || Modifier.isTransient(field.flags())) {
                    continue;
                }
                String name = field.name();
                if (!seenFields.add(name)) continue;
                AnnotationInstance ignore = memberAnnotation(level, name, JQ_IGNORE);
                AnnotationInstance rename = memberAnnotation(level, name, JQ_NAME);
                String wireName = rename != null && rename.value() != null
                        && !rename.value().asString().isEmpty()
                        ? rename.value().asString() : strategy.transform(name);
                Type fieldType = field.type();
                properties.put(name, new JjqOpenApiFilter.Property(wireName,
                        ignore != null, openApiSchemaType(fieldType, index),
                        openApiItemType(fieldType, index)));
                if (ignore == null && memberAnnotation(level, name, JQ_REQUIRED) != null) {
                    required.add(wireName);
                }
            }
        }
        return new JjqOpenApiFilter.Type(openApiSchemaName(clazz), properties, required, null);
    }

    /** A resolved native family plus the Java names of its variants. */
    private record OpenApiPoly(JjqOpenApiFilter.Poly poly, Set<String> subtypeClasses) {
    }

    private static OpenApiPoly openApiPoly(ClassInfo clazz, IndexView index) {
        AnnotationInstance jqType = clazz.declaredAnnotation(JQ_TYPE);
        if (jqType != null) {
            String discriminator = jqType.value("discriminator") != null
                    ? jqType.value("discriminator").asString() : "type";
            Map<String, String> mapping = new LinkedHashMap<>();
            Set<String> subtypeClasses = new LinkedHashSet<>();
            AnnotationValue mappings = jqType.value("mappings");
            if (mappings != null && mappings.asNestedArray().length > 0) {
                for (AnnotationInstance subtype : mappings.asNestedArray()) {
                    AnnotationValue value = subtype.value("value");
                    AnnotationValue type = subtype.value("type");
                    if (value == null || type == null) continue;
                    String subtypeClass = type.asClass().name().toString();
                    subtypeClasses.add(subtypeClass);
                    mapping.put(value.asString(), schemaNameFor(index, subtypeClass));
                }
            } else {
                for (DotName permitted : clazz.permittedSubclasses()) {
                    ClassInfo subtype = index.getClassByName(permitted);
                    if (subtype != null) {
                        subtypeClasses.add(subtype.name().toString());
                        mapping.put(polyWireValue(subtype), openApiSchemaName(subtype));
                    } else {
                        subtypeClasses.add(permitted.toString());
                        String simple = simpleName(permitted.toString());
                        mapping.put(simple, simple);
                    }
                }
            }
            List<String> subtypes = new ArrayList<>(new LinkedHashSet<>(mapping.values()));
            return new OpenApiPoly(
                    new JjqOpenApiFilter.Poly(discriminator, mapping, subtypes),
                    subtypeClasses);
        }
        AnnotationInstance jsonbTypeInfo = clazz.declaredAnnotation(JSONB_TYPE_INFO);
        if (jsonbTypeInfo != null && jsonbTypeInfo.value() != null) {
            String discriminator = jsonbTypeInfo.value("key") != null
                    ? jsonbTypeInfo.value("key").asString() : "@type";
            if (discriminator == null || discriminator.isEmpty()) discriminator = "@type";
            Map<String, String> mapping = new LinkedHashMap<>();
            Set<String> subtypeClasses = new LinkedHashSet<>();
            for (AnnotationInstance subtype : jsonbTypeInfo.value().asNestedArray()) {
                AnnotationValue alias = subtype.value("alias");
                AnnotationValue type = subtype.value("type");
                if (alias == null || type == null) continue;
                String subtypeClass = type.asClass().name().toString();
                subtypeClasses.add(subtypeClass);
                mapping.put(alias.asString(), schemaNameFor(index, subtypeClass));
            }
            if (!mapping.isEmpty()) {
                List<String> subtypes = new ArrayList<>(new LinkedHashSet<>(mapping.values()));
                return new OpenApiPoly(
                        new JjqOpenApiFilter.Poly(discriminator, mapping, subtypes),
                        subtypeClasses);
            }
        }
        AnnotationInstance jqKeys = clazz.declaredAnnotation(JQ_KEYS);
        if (jqKeys != null && jqKeys.value() != null) {
            Set<String> subtypes = new LinkedHashSet<>();
            Set<String> subtypeClasses = new LinkedHashSet<>();
            for (AnnotationInstance key : jqKeys.value().asNestedArray()) {
                AnnotationValue type = key.value("type");
                if (type == null) continue;
                String subtypeClass = type.asClass().name().toString();
                subtypeClasses.add(subtypeClass);
                subtypes.add(schemaNameFor(index, subtypeClass));
            }
            AnnotationValue defaultSubtype = jqKeys.value("defaultSubtype");
            if (defaultSubtype != null && !VOID.equals(defaultSubtype.asClass().name())) {
                String subtypeClass = defaultSubtype.asClass().name().toString();
                subtypeClasses.add(subtypeClass);
                subtypes.add(schemaNameFor(index, subtypeClass));
            }
            return new OpenApiPoly(
                    new JjqOpenApiFilter.Poly(null, Map.of(), new ArrayList<>(subtypes)),
                    subtypeClasses);
        }
        return null;
    }

    private static String openApiSchemaName(ClassInfo clazz) {
        AnnotationInstance schema = clazz.declaredAnnotation(OPENAPI_SCHEMA);
        if (schema != null && schema.value("name") != null
                && !schema.value("name").asString().isEmpty()) {
            return schema.value("name").asString();
        }
        return clazz.simpleName();
    }

    private static String schemaNameFor(IndexView index, String className) {
        ClassInfo info = index.getClassByName(DotName.createSimple(className));
        return info != null ? openApiSchemaName(info) : simpleName(className);
    }

    private static String simpleName(String className) {
        return className.substring(Math.max(className.lastIndexOf('.'),
                className.lastIndexOf('$')) + 1);
    }

    private static ClassInfo superClass(IndexView index, ClassInfo clazz) {
        DotName superName = clazz.superName();
        return superName != null ? index.getClassByName(superName) : null;
    }

    private static AnnotationInstance inheritedClassAnnotation(ClassInfo clazz, IndexView index,
            DotName annotation) {
        for (ClassInfo level = clazz; level != null
                && !level.name().equals(DotName.OBJECT_NAME); level = superClass(index, level)) {
            AnnotationInstance found = level.declaredAnnotation(annotation);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * OpenAPI type of a Java member, matching the JSON shape the mapper
     * produces: maps are objects, collections and arrays are arrays, and
     * arbitrary POJO/record types default to objects.
     */
    static String openApiSchemaType(Type type, IndexView index) {
        return switch (type.kind()) {
            case PRIMITIVE -> switch (type.asPrimitiveType().primitive()) {
                case BOOLEAN -> "boolean";
                case BYTE, SHORT, INT, LONG -> "integer";
                case FLOAT, DOUBLE -> "number";
                case CHAR -> "string";
            };
            case ARRAY -> {
                Type component = type.asArrayType().constituent();
                if (type.asArrayType().dimensions() == 1
                        && component.kind() == Type.Kind.PRIMITIVE
                        && (component.asPrimitiveType().primitive() == org.jboss.jandex.PrimitiveType.Primitive.BYTE
                            || component.asPrimitiveType().primitive() == org.jboss.jandex.PrimitiveType.Primitive.CHAR)) {
                    yield "string";
                }
                yield "array";
            }
            case PARAMETERIZED_TYPE -> {
                String raw = type.name().toString();
                if (("java.util.Optional".equals(raw)
                        || "java.util.concurrent.atomic.AtomicReference".equals(raw))
                        && !type.asParameterizedType().arguments().isEmpty()) {
                    yield openApiSchemaType(type.asParameterizedType().arguments().get(0), index);
                }
                yield scalarOrContainer(raw, index);
            }
            case CLASS -> scalarOrContainer(type.name().toString(), index);
            default -> "object";
        };
    }

    private static String scalarOrContainer(String className, IndexView index) {
        if (className.startsWith("java.time.")) {
            return "string";
        }
        return switch (className) {
            case "java.util.Map", "java.util.SortedMap", "java.util.NavigableMap",
                    "java.util.HashMap", "java.util.TreeMap", "java.util.LinkedHashMap" -> "object";
            case "java.util.List", "java.util.Set", "java.util.Collection", "java.lang.Iterable",
                    "java.util.Queue", "java.util.Deque", "java.util.ArrayList",
                    "java.util.LinkedList", "java.util.HashSet", "java.util.LinkedHashSet",
                    "java.util.TreeSet", "java.util.BitSet" -> "array";
            case "boolean", "java.lang.Boolean",
                    "java.util.concurrent.atomic.AtomicBoolean" -> "boolean";
            case "byte", "short", "int", "long",
                    "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
                    "java.lang.Long", "java.math.BigInteger",
                    "java.util.OptionalInt", "java.util.OptionalLong",
                    "java.util.concurrent.atomic.AtomicInteger",
                    "java.util.concurrent.atomic.AtomicLong" -> "integer";
            case "float", "double", "java.lang.Float", "java.lang.Double",
                    "java.math.BigDecimal", "java.util.OptionalDouble" -> "number";
            case "char", "java.lang.Character", "java.lang.String",
                    "java.lang.CharSequence", "java.lang.StringBuilder", "java.lang.StringBuffer",
                    "java.util.UUID", "java.net.URI", "java.net.URL",
                    "java.util.Date", "java.sql.Date", "java.sql.Time", "java.sql.Timestamp",
                    "java.util.Calendar", "java.util.GregorianCalendar",
                    "java.util.Locale", "java.util.Currency", "java.util.TimeZone",
                    "java.util.regex.Pattern", "java.nio.file.Path", "java.io.File",
                    "java.net.InetAddress", "java.net.Inet4Address", "java.net.Inet6Address",
                    "java.net.InetSocketAddress", "java.lang.Class",
                    "java.nio.ByteBuffer" -> "string";
            default -> {
                ClassInfo info = index.getClassByName(DotName.createSimple(className));
                yield info != null && info.isEnum() ? "string" : "object";
            }
        };
    }

    static String openApiItemType(Type type, IndexView index) {
        if (type.kind() == Type.Kind.PARAMETERIZED_TYPE) {
            String raw = type.name().toString();
            if (("java.util.Optional".equals(raw)
                    || "java.util.concurrent.atomic.AtomicReference".equals(raw))
                    && !type.asParameterizedType().arguments().isEmpty()) {
                return openApiItemType(type.asParameterizedType().arguments().get(0), index);
            }
        }
        if (type.kind() == Type.Kind.CLASS
                && type.name().toString().equals("java.util.BitSet")) {
            return "integer";
        }
        if (type.kind() == Type.Kind.ARRAY) {
            Type component = type.asArrayType().constituent();
            if (type.asArrayType().dimensions() == 1
                    && component.kind() == Type.Kind.PRIMITIVE
                    && (component.asPrimitiveType().primitive() == org.jboss.jandex.PrimitiveType.Primitive.BYTE
                        || component.asPrimitiveType().primitive() == org.jboss.jandex.PrimitiveType.Primitive.CHAR)) {
                return null;
            }
            return openApiSchemaType(component, index);
        }
        if (type.kind() == Type.Kind.PARAMETERIZED_TYPE) {
            List<Type> arguments = type.asParameterizedType().arguments();
            if (!arguments.isEmpty()) {
                return openApiSchemaType(arguments.get(arguments.size() - 1), index);
            }
            return null;
        }
        return null;
    }

    private static AnnotationInstance memberAnnotation(ClassInfo clazz, String name,
            DotName annotation) {
        FieldInfo field = clazz.field(name);
        if (field != null && field.annotation(annotation) != null) {
            return field.annotation(annotation);
        }
        RecordComponentInfo component = clazz.recordComponent(name);
        if (component != null && component.annotation(annotation) != null) {
            return component.annotation(annotation);
        }
        for (MethodInfo method : clazz.methods()) {
            if ((method.name().equals(name) || method.name().equals("get" + capitalize(name))
                    || method.name().equals("is" + capitalize(name)))
                    && method.parameterTypes().isEmpty()
                    && method.annotation(annotation) != null) {
                return method.annotation(annotation);
            }
        }
        return null;
    }

    private static String capitalize(String name) {
        return name.isEmpty() ? name
                : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    @BuildStep
    void registerQuteValueResolver(CurateOutcomeBuildItem curateOutcome,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans) {
        boolean qutePresent = curateOutcome.getApplicationModel().getDependencies().stream()
                .anyMatch(d -> d.getGroupId().equals("io.quarkus")
                        && d.getArtifactId().equals("quarkus-qute"));
        if (!qutePresent) {
            return;
        }
        additionalBeans.produce(AdditionalBeanBuildItem.builder()
                .addBeanClass(QUTE_RESOLVER_CLASS)
                .setDefaultScope(SINGLETON)
                .setUnremovable()
                .build());
    }

    @BuildStep(onlyIf = IsLocalDevelopment.class)
    CardPageBuildItem devUiCard(CurateOutcomeBuildItem curateOutcome,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqDirectReaderBuildItem> directReaders,
            Optional<JjqEndpointReportBuildItem> endpointReport) {
        return createDevUiCard(mappedTypes, polyFamilies, directReaders,
                endpointReport.map(JjqEndpointReportBuildItem::entries).orElse(List.of()),
                bridgeClassNames(curateOutcome.getApplicationModel().getDependencies()));
    }

    /** Card construction split out so the Dev UI payload is unit-testable. */
    static CardPageBuildItem createDevUiCard(
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqDirectReaderBuildItem> directReaders,
            List<EndpointReport.Entry> entries, List<String> bridges) {
        JqObject report = devUiReport(mappedTypes, polyFamilies, directReaders,
                entries, bridges);
        long served = report.get("served").longValue();
        long declined = report.get("declined").longValue();
        long unknown = report.get("unknown").longValue();
        CardPageBuildItem card = new CardPageBuildItem();
        card.addText(CardText.textBuilder().title("Mappings")
                .staticText(mappedTypes.size() + " mapped types | "
                        + polyFamilies.size() + " polymorphic families")
                .build());
        card.addText(CardText.textBuilder().title("Endpoints")
                .staticText(served + " served | " + declined + " declined | "
                        + unknown + " unverifiable")
                .build());
        card.addText(CardText.textBuilder().title("Code generation")
                .staticText(directReaders.size() + " direct readers | "
                        + bridges.size() + " annotation bridges")
                .build());
        card.addBuildTimeData("jjq", report.toJavaObject(), "jjq mapping report");
        card.addPage(Page.rawDataPageBuilder("jjq").title("JSON report")
                .icon("font-awesome-solid:gears")
                .buildTimeDataKey("jjq"));
        return card;
    }

    /** Build-time data behind the Dev UI card, also unit-testable (#300). */
    static JqObject devUiReport(List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<JjqDirectReaderBuildItem> directReaders,
            List<EndpointReport.Entry> entries, List<String> bridges) {
        JqArray.ArrayBuilder mapped = JqArray.arrayBuilder(mappedTypes.size());
        for (JjqMappedTypeBuildItem type : mappedTypes) {
            mapped.add(type.getClassName());
        }
        JqArray.ArrayBuilder families = JqArray.arrayBuilder(polyFamilies.size());
        for (JjqPolyFamilyBuildItem family : polyFamilies) {
            families.add(family.getClassName());
        }
        JqArray.ArrayBuilder readers = JqArray.arrayBuilder(directReaders.size());
        for (JjqDirectReaderBuildItem reader : directReaders) {
            readers.add(reader.getClassName());
        }
        JqArray.ArrayBuilder bridgeNames = JqArray.arrayBuilder(bridges.size());
        for (String bridge : bridges) {
            bridgeNames.add(bridge);
        }
        JqArray.ArrayBuilder endpoints = JqArray.arrayBuilder(entries.size());
        long served = 0;
        long declined = 0;
        long unknown = 0;
        for (EndpointReport.Entry entry : entries) {
            switch (entry.verdict()) {
                case SERVED -> served++;
                case DECLINED -> declined++;
                case UNKNOWN -> unknown++;
                default -> {
                }
            }
            endpoints.add(JqObject.builder()
                    .put("httpMethod", entry.httpMethod())
                    .put("path", entry.path())
                    .put("direction", entry.direction().name())
                    .put("javaType", entry.javaType())
                    .put("verdict", entry.verdict().name())
                    .put("reason", entry.reason() == null
                            ? JqNull.NULL : JqString.of(entry.reason()))
                    .build());
        }
        return JqObject.builder()
                .put("mappedTypes", mapped.build())
                .put("polymorphicFamilies", families.build())
                .put("directReaders", readers.build())
                .put("annotationBridges", bridgeNames.build())
                .put("endpoints", endpoints.build())
                .put("served", served)
                .put("declined", declined)
                .put("unknown", unknown)
                .build();
    }

    @BuildStep
    @Record(ExecutionTime.STATIC_INIT)
    void registerHibernateFormatMapper(Capabilities capabilities,
            JjqBuildTimeConfig config,
            JjqHibernateRecorder hibernateRecorder,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans,
            BuildProducer<ReflectiveClassBuildItem> reflective) {
        if (capabilities.isMissing(Capability.HIBERNATE_ORM)) {
            return;
        }
        // Jackson coexistence is rejected above, so reaching here means a
        // Jackson-free application where ours is the only FormatMapper.
        additionalBeans.produce(AdditionalBeanBuildItem.unremovableOf(JjqFormatMapper.class));
        reflective.produce(ReflectiveClassBuildItem.builder(
                "io.hyperfoil.tools.jjq.jakarta.JqValueJdbcType",
                "io.hyperfoil.tools.jjq.jakarta.JqValueJavaType",
                "io.hyperfoil.tools.jjq.jakarta.JqValueLazyJavaType",
                "io.hyperfoil.tools.jjq.jakarta.JqValueColumnBinder")
                .constructors()
                .reason("jjq: Hibernate JqValue column types and attribute binder")
                .build());
        hibernateRecorder.configureLazyParse(config.hibernate().lazyParse());
    }

    private static final String XML_FORMAT_MAPPER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqXmlFormatMapper";

    @BuildStep
    void registerHibernateXmlFormatMapper(Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans) {
        if (capabilities.isMissing(Capability.HIBERNATE_ORM)) {
            return;
        }
        boolean xmlPresent = curateOutcome.getApplicationModel().getDependencies().stream()
                .anyMatch(d -> d.getGroupId().equals("io.hyperfoil.tools")
                        && d.getArtifactId().equals("jjq-xml"));
        if (!xmlPresent) {
            // The class references jjq-xml; never discover or load it
            // unless the application actually includes the module.
            return;
        }
        additionalBeans.produce(AdditionalBeanBuildItem.builder()
                .addBeanClass(XML_FORMAT_MAPPER_CLASS)
                .setDefaultScope(SINGLETON)
                .setUnremovable()
                .build());
    }

    private static final String JJQ_JSONB_PRODUCER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbProducer";
    private static final String JJQ_JSONB_SERVER_WRITER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbServerMessageBodyWriter";
    private static final String JJQ_JSONB_SERVER_READER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbServerMessageBodyReader";
    private static final String JJQ_JSONB_CLIENT_WRITER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbClientMessageBodyWriter";
    private static final String JJQ_JSONB_CLIENT_READER_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbClientMessageBodyReader";
    private static final String JJQ_JSONB_COMPONENT_CREATOR_CLASS =
            "io.hyperfoil.tools.jjq.quarkus.runtime.JjqQuarkusJsonbComponentCreator";
    private static final String JJQ_JSONB_CREATOR_SPI =
            "io.hyperfoil.tools.jjq.jsonb.JjqJsonbComponentCreator";
    private static final String JJQ_JSONB_PROVIDER_CLASS =
            "io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider";

    /**
     * Drop-in JSON-B integration (issue #317): when a JSON-B capability is
     * present, register a jjq-backed {@code Jsonb} producer that honors
     * {@code JsonbConfigCustomizer} beans, expose the ArC component creator
     * for injected adapters/serializers/deserializers, make those components
     * unremovable CDI beans, and — when {@code quarkus-rest-jsonb} is present
     * — register direct Vert.x buffer server providers plus build-time
     * generated JSON-B mappings and direct readers for discovered REST models.
     */
    @BuildStep
    void registerJsonbIntegration(Capabilities capabilities,
            CurateOutcomeBuildItem curateOutcome,
            CombinedIndexBuildItem combinedIndex,
            BuildProducer<AdditionalBeanBuildItem> additionalBeans,
            BuildProducer<io.quarkus.arc.deployment.AutoAddScopeBuildItem> autoScopes,
            BuildProducer<io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem> serviceProviders,
            BuildProducer<ReflectiveClassBuildItem> reflective,
            BuildProducer<MessageBodyReaderBuildItem> additionalReaders,
            BuildProducer<MessageBodyWriterBuildItem> additionalWriters,
            BuildProducer<GeneratedBeanBuildItem> generatedBeans) {
        if (capabilities.isMissing(Capability.JSONB)) {
            return;
        }
        // Our producer is a non-default bean, so it replaces the
        // quarkus-jsonb @DefaultBean producer without removing Yasson's
        // classes from the classpath (users can exclude Yasson separately).
        additionalBeans.produce(AdditionalBeanBuildItem.builder()
                .addBeanClass(JJQ_JSONB_PRODUCER_CLASS)
                .setUnremovable()
                .build());
        serviceProviders.produce(new ServiceProviderBuildItem(
                JJQ_JSONB_CREATOR_SPI, JJQ_JSONB_COMPONENT_CREATOR_CLASS));
        serviceProviders.produce(new ServiceProviderBuildItem(
                "jakarta.json.bind.spi.JsonbProvider", JJQ_JSONB_PROVIDER_CLASS));
        // Only the two ServiceLoader / JsonbProvider.provider(...) entry points
        // are instantiated reflectively; JjqJsonbBuilder, JjqJsonb,
        // JjqJsonbBridge, JjqJsonbComponentCreator, and JjqJsonbProducer are
        // constructed directly or managed by ArC bytecode.
        reflective.produce(ReflectiveClassBuildItem.builder(
                JJQ_JSONB_PROVIDER_CLASS,
                JJQ_JSONB_COMPONENT_CREATOR_CLASS)
                .constructors()
                .reason("jjq: JSON-B ServiceLoader provider constructors")
                .build());

        // Adapter/serializer/deserializer classes become CDI beans with a
        // singleton scope and receive @Inject dependencies from ArC.
        DotName singleton = DotName.createSimple(Singleton.class.getName());
        autoScopes.produce(io.quarkus.arc.deployment.AutoAddScopeBuildItem.builder()
                .implementsInterface(JSONB_ADAPTER)
                .requiresContainerServices()
                .defaultScope(singleton)
                .unremovable()
                .reason("jjq JSON-B adapter CDI component")
                .build());
        autoScopes.produce(io.quarkus.arc.deployment.AutoAddScopeBuildItem.builder()
                .implementsInterface(JSONB_SERIALIZER)
                .requiresContainerServices()
                .defaultScope(singleton)
                .unremovable()
                .reason("jjq JSON-B serializer CDI component")
                .build());
        autoScopes.produce(io.quarkus.arc.deployment.AutoAddScopeBuildItem.builder()
                .implementsInterface(JSONB_DESERIALIZER)
                .requiresContainerServices()
                .defaultScope(singleton)
                .unremovable()
                .reason("jjq JSON-B deserializer CDI component")
                .build());

        IndexView index = combinedIndex.getIndex();
        Set<String> dependencyBeans = collectJsonbInjectedBeans(index);
        if (!dependencyBeans.isEmpty()) {
            additionalBeans.produce(AdditionalBeanBuildItem.builder()
                    .addBeanClasses(dependencyBeans)
                    .setDefaultScope(singleton)
                    .setUnremovable()
                    .build());
        }

        Collection<ResolvedDependency> deps = curateOutcome.getApplicationModel().getDependencies();
        boolean restJsonb = capabilities.isPresent(Capability.REST)
                && deps.stream().anyMatch(d -> "io.quarkus".equals(d.getGroupId())
                        && "quarkus-rest-jsonb".equals(d.getArtifactId()));
        boolean restClientJsonb = restClientPresent(capabilities, deps)
                && deps.stream().anyMatch(d -> "io.quarkus".equals(d.getGroupId())
                        && "quarkus-rest-client-jsonb".equals(d.getArtifactId()));
        if (restJsonb) {
            additionalBeans.produce(AdditionalBeanBuildItem.builder()
                    .addBeanClass(JJQ_JSONB_SERVER_WRITER_CLASS)
                    .addBeanClass(JJQ_JSONB_SERVER_READER_CLASS)
                    .setDefaultScope(SINGLETON)
                    .setUnremovable()
                    .build());
            // Priorities beat stock quarkus-rest-jsonb (Priorities.USER = 5000),
            // yield to JjqServerMessageBody* (USER +/- 100) for @JqMapped types,
            // and keep builtin=true so explicit user @Providers still win.
            additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                    JJQ_JSONB_SERVER_READER_CLASS, Object.class.getName())
                    .setMediaTypeStrings(JSON_MEDIA_TYPES)
                    .setBuiltin(true)
                    .setPriority(Priorities.USER - 50)
                    .setRuntimeType(RuntimeType.SERVER)
                    .build());
            additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                    JJQ_JSONB_SERVER_WRITER_CLASS, Object.class.getName())
                    .setMediaTypeStrings(JSON_MEDIA_TYPES)
                    .setBuiltin(true)
                    .setPriority(Priorities.USER + 50)
                    .setRuntimeType(RuntimeType.SERVER)
                    .build());
        }
        if (restClientJsonb) {
            additionalBeans.produce(AdditionalBeanBuildItem.builder()
                    .addBeanClass(JJQ_JSONB_CLIENT_WRITER_CLASS)
                    .addBeanClass(JJQ_JSONB_CLIENT_READER_CLASS)
                    .setDefaultScope(SINGLETON)
                    .setUnremovable()
                    .build());
            additionalReaders.produce(new MessageBodyReaderBuildItem.Builder(
                    JJQ_JSONB_CLIENT_READER_CLASS, Object.class.getName())
                    .setMediaTypeStrings(JSON_MEDIA_TYPES)
                    .setBuiltin(true)
                    .setPriority(Priorities.USER - 50)
                    .setRuntimeType(RuntimeType.CLIENT)
                    .build());
            additionalWriters.produce(new MessageBodyWriterBuildItem.Builder(
                    JJQ_JSONB_CLIENT_WRITER_CLASS, Object.class.getName())
                    .setMediaTypeStrings(JSON_MEDIA_TYPES)
                    .setBuiltin(true)
                    .setPriority(Priorities.USER + 50)
                    .setRuntimeType(RuntimeType.CLIENT)
                    .build());
        }
        if (restJsonb || restClientJsonb) {
            RestModelDiscovery.Result jsonbRestModels = RestModelDiscovery.discover(index);
            for (String modelClass : jsonbRestModels.allModelTypes()) {
                reflective.produce(ReflectiveClassBuildItem.builder(modelClass)
                        .methods().constructors().fields()
                        .reason("jjq: JSON-B REST model reflection fallback")
                        .build());
            }
            JsonbBytecodeGenerator.generate(jsonbRestModels,
                    new GeneratedBeanGizmo2Adaptor(generatedBeans),
                    Thread.currentThread().getContextClassLoader());
        }
    }

    /**
     * Collect plain dependency classes injected into JSON-B components
     * (adapters, serializers, deserializers, and classes referenced from
     * their annotations), recursively, so ArC can satisfy those injection
     * points. Interfaces, abstract types, producer-supplied types, and
     * classes without a no-arg or {@code @Inject} constructor are skipped:
     * registering those would duplicate user producers or create invalid
     * beans. Existing CDI beans and JSON-B components keep their own scopes.
     */
    static Set<String> collectJsonbInjectedBeans(IndexView index) {
        Set<DotName> components = new LinkedHashSet<>();
        Set<DotName> componentImplementors = new LinkedHashSet<>();
        for (DotName iface : List.of(JSONB_ADAPTER, JSONB_SERIALIZER, JSONB_DESERIALIZER)) {
            for (ClassInfo info : index.getAllKnownImplementors(iface)) {
                if (!info.isInterface() && !Modifier.isAbstract(info.flags())) {
                    components.add(info.name());
                    componentImplementors.add(info.name());
                }
            }
        }
        for (DotName ann : List.of(JSONB_TYPE_ADAPTER, JSONB_TYPE_SERIALIZER,
                JSONB_TYPE_DESERIALIZER)) {
            for (AnnotationInstance instance : index.getAnnotations(ann)) {
                DotName target = reflectedAnnotationClass(instance, ann);
                if (target != null && !VOID.equals(target)) {
                    components.add(target);
                }
            }
        }
        Set<DotName> producedTypes = collectProducedTypes(index);
        Set<String> beans = new LinkedHashSet<>();
        ArrayDeque<DotName> queue = new ArrayDeque<>(components);
        Set<DotName> seen = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            DotName current = queue.removeFirst();
            if (!seen.add(current)) continue;
            ClassInfo info = index.getClassByName(current);
            if (info == null) continue;
            for (FieldInfo field : info.fields()) {
                if (field.annotation(JAKARTA_INJECT) == null) continue;
                DotName type = field.type().name();
                String name = type.toString();
                if (name.startsWith("java.") || name.startsWith("jakarta.")
                        || name.startsWith("javax.")) {
                    continue;
                }
                if (!seen.contains(type)) {
                    queue.add(type);
                }
                if (componentImplementors.contains(type) || producedTypes.contains(type)) {
                    continue;
                }
                ClassInfo dependency = index.getClassByName(type);
                if (dependency == null || dependency.isInterface() || dependency.isAnnotation()
                        || Modifier.isAbstract(dependency.flags())
                        || !hasInjectableConstructor(dependency)) {
                    continue;
                }
                beans.add(name);
            }
        }
        return beans;
    }

    /** Whether the class exposes a non-private no-arg or {@code @Inject}-annotated constructor. */
    private static boolean hasInjectableConstructor(ClassInfo info) {
        for (org.jboss.jandex.MethodInfo constructor : info.constructors()) {
            if (Modifier.isPrivate(constructor.flags())) continue;
            if (constructor.parametersCount() == 0
                    || constructor.hasAnnotation(JAKARTA_INJECT)) {
                return true;
            }
        }
        return false;
    }

    /** Types supplied by any {@code @Produces} method/field (including supertypes). */
    private static Set<DotName> collectProducedTypes(IndexView index) {
        Set<DotName> out = new LinkedHashSet<>();
        for (AnnotationInstance produces : index.getAnnotations(PRODUCES)) {
            DotName produced = null;
            if (produces.target().kind() == AnnotationTarget.Kind.METHOD) {
                produced = produces.target().asMethod().returnType().name();
            } else if (produces.target().kind() == AnnotationTarget.Kind.FIELD) {
                produced = produces.target().asField().type().name();
            }
            if (produced != null) {
                collectTypeHierarchy(produced, index, out, new LinkedHashSet<>());
            }
        }
        return out;
    }

    private static void collectTypeHierarchy(DotName name, IndexView index,
            Set<DotName> out, Set<DotName> visited) {
        if (name == null || name.equals(DotName.createSimple("java.lang.Object"))
                || !visited.add(name)) {
            return;
        }
        out.add(name);
        ClassInfo info = index.getClassByName(name);
        if (info == null) return;
        collectTypeHierarchy(info.superName(), index, out, visited);
        for (DotName iface : info.interfaceNames()) {
            collectTypeHierarchy(iface, index, out, visited);
        }
    }

}
