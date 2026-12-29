package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqAdapter;
import io.hyperfoil.tools.jjq.mapper.JqBuilder;
import io.hyperfoil.tools.jjq.mapper.JqConverter;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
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

    @Test
    void mappedTypesRegisterFieldMetadata() throws Exception {
        List<ReflectiveClassBuildItem> items = register(
                List.of(new JjqMappedTypeBuildItem(Mapped.class.getName(),
                        JjqProcessor.mappingClassNameFor(Mapped.class.getName()))),
                Mapped.class);

        assertTrue(itemFor(items, Mapped.class).isFields());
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

    private static ReflectiveClassBuildItem itemFor(List<ReflectiveClassBuildItem> items,
            Class<?> type) {
        return items.stream()
                .filter(item -> item.getClassNames().contains(type.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no reflection registration for " + type.getName()));
    }
}
