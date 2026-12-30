package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqAdapter;
import io.hyperfoil.tools.jjq.mapper.JqBuilder;
import io.hyperfoil.tools.jjq.mapper.JqConverter;
import io.hyperfoil.tools.jjq.mapper.JqEnum;
import io.hyperfoil.tools.jjq.mapper.JqId;
import io.hyperfoil.tools.jjq.mapper.JqKey;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqType;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqBuildTimeConfig;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqHibernateRecorder;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.deployment.Capabilities;
import io.quarkus.deployment.Capability;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveMethodBuildItem;
import io.quarkus.deployment.pkg.builditem.CurateOutcomeBuildItem;
import jakarta.enterprise.inject.Produces;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/**
 * Native-image reflection registration for model metadata that is not
 * reachable through the REST closure (issue #287): {@code @JqMapped}
 * fields, builder/converter classes referenced only from annotations, and
 * Hibernate JSON columns.
 */
class JjqReflectionRegistrationTest {

    @JqMapped
    record Mapped(String value) {
    }

    @JqBuilder(value = Built.Builder.class, factory = "builder", prefix = "")
    static class Built {
        static Builder builder() {
            return new Builder();
        }

        static class Builder {
            Builder value(String value) {
                return this;
            }

            Built build() {
                return new Built();
            }
        }
    }

    public static class UpperConverter implements ValueConverter<String> {
        @Override
        public String fromJqValue(JqValue value) {
            return null;
        }

        @Override
        public JqValue toJqValue(String value) {
            return null;
        }
    }

    static class Converted {
        @JqConverter(UpperConverter.class)
        String value;
    }

    public static class Adapted {
        public static Adapted fromWire(String wire) {
            return new Adapted();
        }

        public String toWire() {
            return "wire";
        }
    }

    record AdaptedHolder(@JqAdapter(from = "fromWire", to = "toWire") Adapted adapted) {
    }

    static class AdaptedFieldHolder {
        @JqAdapter(from = "fromWire", to = "toWire")
        Adapted adapted;
    }

    @Entity
    static class JsonEntity {
        @Id
        public long id;

        @JdbcTypeCode(SqlTypes.JSON)
        public JsonPayload payload;
    }

    record JsonPayload(String value) {
    }

    enum PlainEnum {
        ALPHA, BETA
    }

    @JqEnum
    enum AnnotatedEnum {
        ONE, TWO
    }

    enum CompiledEnum {
        FIRST, SECOND
    }

    record UnmappedNested(String label) {
    }

    @JqMapped
    record VerifiedRecord(String name, PlainEnum plain, CompiledEnum compiled,
            UnmappedNested nested) {
    }

    @JqMapped
    @JqId("id")
    record IdRecord(String id, String name) {
    }

    @JqMapped
    @JqName("aliased")
    record NamedRecord(String value) {
    }

    @JqMapped
    static class VerifiedPojo {
        public String value;
    }

    @JqKeys(@JqKey(value = "a", type = KeyBranch.class))
    sealed interface KeyPoly permits KeyBranch {
    }

    record KeyBranch(String a) implements KeyPoly {
    }

    @JqType
    sealed interface TypePoly permits TypeBranch {
    }

    record TypeBranch(String b) implements TypePoly {
    }

    static class CustomizerBean implements JqMapperCustomizer {
        @Override
        public void customize(JqMapper.Builder builder) {
        }
    }

    static class CustomMapperProducer {
        @Produces
        JqMapper mapper() {
            return JqMapper.create();
        }
    }

    @Test
    void mappedTypesWithoutGeneratedMappingRegisterFieldMetadata() throws Exception {
        // Simulates a @JqMapped type whose annotation processor did not run
        // (documented reflection fallback, issue #287): full field metadata
        // must still be registered even outside the REST closure.
        List<ReflectiveClassBuildItem> items = register(
                List.of(new JjqMappedTypeBuildItem(Mapped.class.getName(),
                        Mapped.class.getName() + "_Missing_JqMapping")),
                Mapped.class);

        assertTrue(itemFor(items, Mapped.class).isFields());
    }

    @Test
    void verifiedMappedRecordSkipsReflectionWhileNestedAndMappingStayRegistered() throws Exception {
        String mappingClass = JjqProcessor.mappingClassNameFor(VerifiedRecord.class.getName());
        List<ReflectiveMethodBuildItem> methods = new ArrayList<>();
        List<ReflectiveClassBuildItem> items = register(
                ProducerOptions.defaults(false), false,
                List.of(new JjqMappedTypeBuildItem(VerifiedRecord.class.getName(), mappingClass)),
                List.of(new JjqEnumBindingBuildItem(CompiledEnum.class.getName(),
                        JjqProcessor.enumBindingClassNameFor(CompiledEnum.class.getName()))),
                List.of(),
                methods,
                VerifiedRecord.class, PlainEnum.class, CompiledEnum.class, UnmappedNested.class);

        assertFalse(hasItem(items, VerifiedRecord.class.getName()),
                "verified @JqMapped record needs no reflection when fast paths are guaranteed");
        assertFalse(hasItem(items, CompiledEnum.class.getName()),
                "compiled _EnumBinding enum needs no reflection when fast paths are guaranteed");
        assertTrue(itemFor(items, UnmappedNested.class).isFields(),
                "nested unmapped model still keeps full reflection registration");

        assertFalse(hasItem(items, PlainEnum.class.getName()),
                "plain enum narrows to a single values() method item rather than class-wide reflection");
        assertEquals(1, methods.size());
        assertEquals(PlainEnum.class.getName(), methods.get(0).getDeclaringClass());
        assertEquals("values", methods.get(0).getName());
        assertEquals(0, methods.get(0).getParams().length);

        ReflectiveClassBuildItem mapping = itemForName(items, mappingClass);
        assertTrue(mapping.isWeak() && mapping.isConstructors(),
                "weak *_JqMapping constructor registration stays intact for JqMapper.create()");
    }

    @Test
    void verifiedPojoAndRuntimeAnnotatedRecordsKeepFullReflection() throws Exception {
        List<JjqMappedTypeBuildItem> mapped = List.of(
                new JjqMappedTypeBuildItem(VerifiedPojo.class.getName(),
                        JjqProcessor.mappingClassNameFor(VerifiedPojo.class.getName())),
                new JjqMappedTypeBuildItem(IdRecord.class.getName(),
                        JjqProcessor.mappingClassNameFor(IdRecord.class.getName())),
                new JjqMappedTypeBuildItem(NamedRecord.class.getName(),
                        JjqProcessor.mappingClassNameFor(NamedRecord.class.getName())));

        List<ReflectiveClassBuildItem> items = register(
                ProducerOptions.defaults(false), false,
                mapped, List.of(), List.of(),
                VerifiedPojo.class, IdRecord.class, NamedRecord.class);

        assertTrue(itemFor(items, VerifiedPojo.class).isFields(),
                "mutable POJOs keep reflection for updateValue and private-field handles");
        assertTrue(itemFor(items, IdRecord.class).isFields(),
                "@JqId records keep reflection for IdInfo / view fallback");
        assertTrue(itemFor(items, NamedRecord.class).isFields(),
                "records with class-level @JqName keep reflection metadata");
    }

    @Test
    void annotatedEnumNotCompiledKeepsFullReflection() throws Exception {
        List<ReflectiveClassBuildItem> items = register(
                ProducerOptions.defaults(false), false,
                List.of(new JjqMappedTypeBuildItem(AnnotatedEnum.class.getName(),
                        JjqProcessor.mappingClassNameFor(AnnotatedEnum.class.getName()))),
                List.of(), List.of(),
                AnnotatedEnum.class);

        ReflectiveClassBuildItem item = itemFor(items, AnnotatedEnum.class);
        assertTrue(item.isMethods() && item.isConstructors() && item.isFields(),
                "annotated enums without a compiled binding keep full reflection");
    }

    @Test
    void escapeHatchesRestoreFullReflectionForVerifiedRecordsAndCompiledEnums() throws Exception {
        List<JjqMappedTypeBuildItem> mapped = List.of(
                new JjqMappedTypeBuildItem(VerifiedRecord.class.getName(),
                        JjqProcessor.mappingClassNameFor(VerifiedRecord.class.getName())));
        List<JjqEnumBindingBuildItem> enums = List.of(
                new JjqEnumBindingBuildItem(CompiledEnum.class.getName(),
                        JjqProcessor.enumBindingClassNameFor(CompiledEnum.class.getName())));

        // 1. JqMapperCustomizer in index
        List<ReflectiveClassBuildItem> withCustomizer = register(
                ProducerOptions.defaults(false), false, mapped, enums, List.of(),
                VerifiedRecord.class, PlainEnum.class, CompiledEnum.class, UnmappedNested.class,
                CustomizerBean.class);
        assertTrue(itemFor(withCustomizer, VerifiedRecord.class).isFields());
        assertTrue(itemFor(withCustomizer, CompiledEnum.class).isFields());

        // 2. Custom @Produces JqMapper in index
        List<ReflectiveClassBuildItem> withProducer = register(
                ProducerOptions.defaults(false), false, mapped, enums, List.of(),
                VerifiedRecord.class, PlainEnum.class, CompiledEnum.class, UnmappedNested.class,
                CustomMapperProducer.class);
        assertTrue(itemFor(withProducer, VerifiedRecord.class).isFields());
        assertTrue(itemFor(withProducer, CompiledEnum.class).isFields());

        // 3. JSON-B capability present
        List<ReflectiveClassBuildItem> withJsonb = register(
                ProducerOptions.defaults(false), true, mapped, enums, List.of(),
                VerifiedRecord.class, PlainEnum.class, CompiledEnum.class, UnmappedNested.class);
        assertTrue(itemFor(withJsonb, VerifiedRecord.class).isFields());
        assertTrue(itemFor(withJsonb, CompiledEnum.class).isFields());

        // 4. Non-default ProducerOptions disabling fast paths (e.g. case-insensitive properties)
        ProducerOptions caseInsensitive = new ProducerOptions(false,
                io.hyperfoil.tools.jjq.mapper.JqInclude.Include.ALWAYS,
                io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.IDENTITY, null,
                false, false, false, true, false, false, false, false, false, false,
                false, false, true, true, io.hyperfoil.tools.jjq.value.ParseOptions.defaults());
        List<ReflectiveClassBuildItem> withFlag = register(
                caseInsensitive, false, mapped, enums, List.of(),
                VerifiedRecord.class, PlainEnum.class, CompiledEnum.class, UnmappedNested.class);
        assertTrue(itemFor(withFlag, VerifiedRecord.class).isFields());
        assertTrue(itemFor(withFlag, CompiledEnum.class).isFields());
    }

    @Test
    void polymorphicInterfacesAreTrimmedWhileSubtypesStayRegistered() throws Exception {
        List<ReflectiveClassBuildItem> items = register(
                ProducerOptions.defaults(false), false,
                List.of(), List.of(),
                List.of(new JjqPolyFamilyBuildItem(KeyPoly.class.getName()),
                        new JjqPolyFamilyBuildItem(TypePoly.class.getName())),
                KeyPoly.class, KeyBranch.class, TypePoly.class, TypeBranch.class);

        assertFalse(hasItem(items, KeyPoly.class.getName()),
                "@JqKeys interface needs no reflection when baked into producer");
        assertTrue(itemFor(items, KeyBranch.class).isFields(),
                "unmapped @JqKeys subtype still keeps full reflection");

        ReflectiveClassBuildItem typePoly = itemFor(items, TypePoly.class);
        assertFalse(typePoly.isConstructors(), "@JqType interface needs no constructors");
        assertFalse(typePoly.isMethods(), "@JqType interface needs no methods");
        assertFalse(typePoly.isPublicMethods(), "@JqType interface needs no public methods");
        assertFalse(typePoly.isFields(), "@JqType interface needs no fields");
        assertTrue(itemFor(items, TypeBranch.class).isFields(),
                "unmapped @JqType subtype still keeps full reflection");
    }

    @Test
    void hibernateAndJsonbRegistrationsAreNarrowed() throws Exception {
        // Hibernate: constructors only (no methods, no fields)
        List<ReflectiveClassBuildItem> hibItems = new ArrayList<>();
        JjqBuildTimeConfig config = (JjqBuildTimeConfig) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { JjqBuildTimeConfig.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("hibernate")) {
                        return (JjqBuildTimeConfig.HibernateConfig) () -> false;
                    }
                    return null;
                });
        new JjqProcessor().registerHibernateFormatMapper(
                new Capabilities(Set.of(Capability.HIBERNATE_ORM)),
                config,
                new JjqHibernateRecorder(),
                bean -> {},
                hibItems::add);
        assertEquals(1, hibItems.size());
        ReflectiveClassBuildItem hib = hibItems.get(0);
        assertTrue(hib.isConstructors());
        assertFalse(hib.isMethods(), "Hibernate JqValue descriptors only need constructor reflection");
        assertFalse(hib.isFields());

        // JSON-B: only the two ServiceLoader providers, constructors only
        List<ReflectiveClassBuildItem> jsonbItems = new ArrayList<>();
        var emptyIndex = Index.of(new Class<?>[0]);
        ApplicationModel emptyModel = (ApplicationModel) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { ApplicationModel.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDependencies" -> List.of();
                    case "toString" -> "empty";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        new JjqProcessor().registerJsonbIntegration(
                new Capabilities(Set.of(Capability.JSONB)),
                new CurateOutcomeBuildItem(emptyModel),
                new CombinedIndexBuildItem(emptyIndex, emptyIndex),
                bean -> {},
                scope -> {},
                sp -> {},
                jsonbItems::add,
                r -> {},
                w -> {},
                gb -> {});
        assertEquals(1, jsonbItems.size());
        ReflectiveClassBuildItem jsonb = jsonbItems.get(0);
        assertTrue(jsonb.isConstructors());
        assertFalse(jsonb.isMethods());
        assertFalse(jsonb.isFields());
        assertEquals(Set.of(
                "io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider",
                "io.hyperfoil.tools.jjq.quarkus.runtime.JjqQuarkusJsonbComponentCreator"),
                Set.copyOf(jsonb.getClassNames()));
    }

    @Test
    void builderAndConverterClassesAreRegistered() throws Exception {
        List<ReflectiveClassBuildItem> items = register(List.of(),
                Built.class, Converted.class);

        assertTrue(itemFor(items, Built.Builder.class).isMethods());
        assertTrue(itemFor(items, UpperConverter.class).isMethods());
    }

    @Test
    void adapterTargetTypesAreRegistered() throws Exception {
        List<ReflectiveClassBuildItem> items = register(List.of(),
                AdaptedHolder.class, AdaptedFieldHolder.class, Adapted.class);

        assertTrue(itemFor(items, Adapted.class).isMethods());
    }

    @Test
    void hibernateJsonFieldTypeIsRegistered() throws Exception {
        List<ReflectiveClassBuildItem> items = register(List.of(), JsonEntity.class);

        assertTrue(itemFor(items, JsonPayload.class).isFields());
    }

    @Test
    void dupHashSeedIsRuntimeInitialized() throws Exception {
        var item = new JjqProcessor().runtimeInitializedDupHashSeed();
        String expected = "io.hyperfoil.tools.jjq.value.JqValues$DupHashSeed";
        org.junit.jupiter.api.Assertions.assertEquals(expected, item.getClassName());
        org.junit.jupiter.api.Assertions.assertNotNull(
                Class.forName(expected, false, getClass().getClassLoader()));
    }

    private static List<ReflectiveClassBuildItem> register(
            List<JjqMappedTypeBuildItem> mappedTypes, Class<?>... indexed) throws Exception {
        var index = Index.of(indexed);
        List<ReflectiveClassBuildItem> items = new ArrayList<>();
        new JjqProcessor().registerForReflection(
                new JjqRestReplacementBuildItem(false),
                new CombinedIndexBuildItem(index, index),
                mappedTypes,
                List.of(),
                List.of(),
                items::add);
        return items;
    }

    private static List<ReflectiveClassBuildItem> register(
            ProducerOptions options,
            boolean jsonbPresent,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqEnumBindingBuildItem> enumBindings,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            Class<?>... indexed) throws Exception {
        return register(options, jsonbPresent, mappedTypes, enumBindings, polyFamilies,
                new ArrayList<>(), indexed);
    }

    private static List<ReflectiveClassBuildItem> register(
            ProducerOptions options,
            boolean jsonbPresent,
            List<JjqMappedTypeBuildItem> mappedTypes,
            List<JjqEnumBindingBuildItem> enumBindings,
            List<JjqPolyFamilyBuildItem> polyFamilies,
            List<ReflectiveMethodBuildItem> reflectiveMethods,
            Class<?>... indexed) throws Exception {
        var index = Index.of(indexed);
        List<ReflectiveClassBuildItem> items = new ArrayList<>();
        new JjqProcessor().registerForReflection(
                options,
                jsonbPresent,
                new JjqRestReplacementBuildItem(false),
                new CombinedIndexBuildItem(index, index),
                mappedTypes,
                enumBindings,
                polyFamilies,
                List.of(),
                items::add,
                reflectiveMethods::add);
        return items;
    }

    private static boolean hasItem(List<ReflectiveClassBuildItem> items, String className) {
        return items.stream().anyMatch(item -> item.getClassNames().contains(className));
    }

    private static ReflectiveClassBuildItem itemFor(List<ReflectiveClassBuildItem> items,
            Class<?> type) {
        return itemForName(items, type.getName());
    }

    private static ReflectiveClassBuildItem itemForName(List<ReflectiveClassBuildItem> items,
            String className) {
        return items.stream()
                .filter(item -> item.getClassNames().contains(className))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no reflection registration for " + className));
    }
}
