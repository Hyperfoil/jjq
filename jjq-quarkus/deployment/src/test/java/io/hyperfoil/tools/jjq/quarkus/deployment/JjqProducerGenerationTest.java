package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.AnnotatedElement;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.quarkus.test.AliasBridge;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.quarkus.maven.dependency.ResolvedDependency;
import io.quarkus.maven.dependency.ResolvedDependencyBuilder;

/**
 * The augmentation-time mapper producer must construct mappings and bridges
 * with direct constructor calls: {@code Class.forName} /
 * {@code getDeclaredConstructor} / {@code newInstance} have no place in the
 * default startup path. Inspected at the bytecode level because behavior
 * tests alone cannot tell direct construction from reflective loading.
 */
class JjqProducerGenerationTest {

    @Test
    void generatedProducerConstructsDirectly() {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateMapperProducer((name, data) -> classes.put(name, data),
                List.of("com.example.Foo_JqMapping"), true,
                List.of("com.example.TestBridge"), List.of("com.example.Foo_EnumBinding"),
                List.of("com.example.Foo_DirectReader"), java.util.Map.of(), java.util.Map.of(),
                Map.of(ShapeBase.class, new io.hyperfoil.tools.jjq.mapper.PolyConfig("method",
                        Map.of("A", ShapeA.class, "B", ShapeB.class), true)),
                Map.of(NodeBase.class, new io.hyperfoil.tools.jjq.mapper.KeyPolyConfig(
                        List.of(new io.hyperfoil.tools.jjq.mapper.KeyPolyConfig.KeyRule("a", NodeA.class)),
                        NodeB.class)),
                true);

        assertEquals(
                List.of("io/hyperfoil/tools/jjq/quarkus/generated/JjqMapperProducer.class"),
                List.copyOf(classes.keySet()));
        String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
        for (String expected : List.of(
                "com/example/Foo_JqMapping",
                "com/example/TestBridge",
                "com/example/Foo_EnumBinding",
                "com/example/Foo_DirectReader",
                "registerDirectReader",
                "failOnUnknownProperties",
                "registerEnum",
                "registerPoly",
                "registerKeys",
                "PolyConfig",
                "KeyPolyConfig",
                "produceProblemPolicy",
                "JqProblemPolicy",
                "produceMapper",
                "Reserve",
                "Priority",
                "JjqMapperCustomizers",
                "generatedMappingsEnabled",
                "namingStrategy",
                "parseOptions")) {
            assertTrue(pool.contains(expected), "emitted class should reference " + expected);
        }
        for (String banned : List.of(
                "forName",
                "getDeclaredConstructor",
                "newInstance",
                "getAnnotation",
                "getPermittedSubclasses")) {
            assertFalse(pool.contains(banned), "emitted class must not reference " + banned);
        }
    }

    /** ServiceLoader-shaped bridge with a private constructor: not directly constructible. */
    public static class NoNoArgBridge implements AnnotationBridge {
        private NoNoArgBridge() {
        }

        @Override
        public String resolveFieldName(AnnotatedElement element) {
            return null;
        }

        @Override
        public boolean isIgnored(AnnotatedElement element) {
            return false;
        }

        @Override
        public JqInclude.Include resolveInclusion(AnnotatedElement element) {
            return null;
        }

        @Override
        public JqNaming.Strategy resolveNaming(Class<?> type) {
            return null;
        }
    }

    /** Package-private + abstract: has a public constructor but is not constructible. */
    abstract static class InaccessibleBridge implements AnnotationBridge {
        public InaccessibleBridge() {
        }

        @Override
        public String resolveFieldName(AnnotatedElement element) {
            return null;
        }

        @Override
        public boolean isIgnored(AnnotatedElement element) {
            return false;
        }

        @Override
        public JqInclude.Include resolveInclusion(AnnotatedElement element) {
            return null;
        }

        @Override
        public JqNaming.Strategy resolveNaming(Class<?> type) {
            return null;
        }
    }

    @Test
    void serviceLoaderBridgeNeedsPublicNoArgConstructor() {
        ClassLoader cl = getClass().getClassLoader();
        assertDoesNotThrow(() -> JjqProcessor.validateServiceBridge(
                AliasBridge.class.getName(), cl));
        assertThrows(IllegalStateException.class, () -> JjqProcessor.validateServiceBridge(
                NoNoArgBridge.class.getName(), cl));
        assertThrows(IllegalStateException.class, () -> JjqProcessor.validateServiceBridge(
                InaccessibleBridge.class.getName(), cl));
    }

    @RegisterRestClient
    interface ClientApi {
        @jakarta.ws.rs.GET
        Greeting greeting();

        @jakarta.ws.rs.GET
        java.util.concurrent.CompletionStage<Greeting> async();

        @jakarta.ws.rs.GET
        List<Greeting> list();

        @jakarta.ws.rs.GET
        org.jboss.resteasy.reactive.RestResponse<Greeting> wrapped();
    }

    @Test
    void clientResponseTypesBecomeDirectReaderTargets() throws Exception {
        Index index = Index.of(ClientApi.class);
        JjqProcessor.RequestTypes types = JjqProcessor.requestClassNames(
                index, Set.of(Greeting.class.getName()));
        assertTrue(types.bodies().contains(Greeting.class.getName()),
                "plain and async response payloads need a reader");
        assertTrue(types.listElements().contains(Greeting.class.getName()),
                "List<Greeting> responses need an element reader");
    }

    @Test
    void serviceLoaderBridgesAreDiscovered(@TempDir Path tempDir) throws Exception {
        Path serviceFile = tempDir.resolve("META-INF/services/"
                + AnnotationBridge.class.getName());
        Files.createDirectories(serviceFile.getParent());
        Files.writeString(serviceFile, AliasBridge.class.getName());
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(List.of(AliasBridge.class.getName()),
                    JjqProcessor.discoverServiceLoaderBridges(loader,
                            JjqProcessor.builtInBridgeClassNames()));
            Set<String> excluded = new java.util.LinkedHashSet<>(
                    JjqProcessor.builtInBridgeClassNames());
            excluded.add(AliasBridge.class.getName());
            assertTrue(JjqProcessor.discoverServiceLoaderBridges(loader, excluded).isEmpty(),
                    "explicitly selected bridges must not be discovered twice");
        }
    }

    @Test
    void generatedProducerHandlesEmptyModel() {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateMapperProducer((name, data) -> classes.put(name, data),
                List.of(), false, List.of(), List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), false);

        assertEquals(1, classes.size());
        String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
        assertTrue(pool.contains("produceMapper"));
        assertFalse(pool.contains("forName"));
    }

    @Test
    void generatedProducerReusesCompileTimeDirectReaders() {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateMapperProducer((name, data) -> classes.put(name, data),
                List.of("com.example.Foo_JqMapping"), false,
                List.of(), List.of(), List.of(), Map.of(), Map.of(),
                java.util.Set.of("com.example.Foo_JqMapping"),
                Map.of("com.example.Foo_JqMapping", ShapeA.class),
                Map.of("com.example.Foo_JqMapping", ShapeA.class),
                Map.of(), Map.of(), false);

        assertEquals(1, classes.size());
        String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
        assertTrue(pool.contains("directReader"));
        assertTrue(pool.contains("listOf"));
        assertTrue(pool.contains("arrayOf"));
        assertTrue(pool.contains("registerDirectReader"));
        assertTrue(pool.contains("registerDirectListReader"));
        assertTrue(pool.contains("registerDirectArrayReader"));
        assertFalse(pool.contains("_DirectReader"));
    }

    @Test
    void httpProblemDetectionMatchesExtensionCoordinates() {
        var rest = dependency("io.quarkus", "quarkus-rest");
        var problem = dependency("io.quarkiverse.httpproblem", "quarkus-http-problem");
        assertTrue(JjqProcessor.httpProblemPresent(List.of(rest, problem)));
        assertFalse(JjqProcessor.httpProblemPresent(List.of(rest)));
        assertFalse(JjqProcessor.httpProblemPresent(
                List.of(dependency("other.group", "quarkus-http-problem"))));
        assertFalse(JjqProcessor.httpProblemPresent(List.of()));
    }

    @Test
    void problemWriterWantedNeedsProblemWithoutEngine() {
        var problem = dependency("io.quarkiverse.httpproblem", "quarkus-http-problem");
        var jsonb = dependency("io.quarkus", "quarkus-rest-jsonb");
        var jackson = dependency("io.quarkus", "quarkus-rest-jackson");
        assertTrue(JjqProcessor.problemWriterWanted(List.of(problem)));
        assertFalse(JjqProcessor.problemWriterWanted(List.of(problem, jsonb)));
        assertFalse(JjqProcessor.problemWriterWanted(List.of(problem, jackson)));
        assertFalse(JjqProcessor.problemWriterWanted(List.of(jsonb)));
        assertFalse(JjqProcessor.problemWriterWanted(List.of()));
    }

    @Test
    void restReplacementDefaultsAutoSafe() {
        assertTrue(JjqProcessor.restReplacementEnabled(Optional.empty(), false),
                "sole JSON engine: replacement is on by default");
        assertFalse(JjqProcessor.restReplacementEnabled(Optional.empty(), true),
                "coexisting JSON engine: replacement is off by default");
        assertTrue(JjqProcessor.restReplacementEnabled(Optional.of(true), true),
                "explicit true wins over a coexisting engine");
        assertFalse(JjqProcessor.restReplacementEnabled(Optional.of(false), false),
                "explicit false wins over the sole-engine default");
    }

    private static ResolvedDependency dependency(String group, String artifact) {
        return ResolvedDependencyBuilder.newInstance()
                .setGroupId(group).setArtifactId(artifact).setVersion("3.38.2").build();
    }

    sealed interface ShapeBase permits ShapeA, ShapeB {}

    record ShapeA(String method, String a) implements ShapeBase {}

    record ShapeB(String method, String b) implements ShapeBase {}

    @io.hyperfoil.tools.jjq.mapper.JqKeys(value = {
            @io.hyperfoil.tools.jjq.mapper.JqKey(value = "a", type = NodeA.class)
    }, defaultSubtype = NodeB.class)
    sealed interface NodeBase permits NodeA, NodeB {}

    record NodeA(int a) implements NodeBase {}

    record NodeB(int b) implements NodeBase {}
}
