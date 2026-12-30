package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Verifies GraalVM Native Image {@code reachability-metadata.json} emission by
 * {@link JqMapperProcessor} across generated records, nested types, POJO
 * private-field handles, plain/annotated enums, polymorphic families,
 * reflection-only fallbacks, and {@code -A} processor options.
 */
class ReachabilityMetadataTest {

    @TempDir
    Path tempDir;

    private record CompileResult(Path outputDir, List<Path> metadataFiles) {
        Path singleMetadataFile() {
            assertEquals(1, metadataFiles.size(), "expected one metadata file, got " + metadataFiles);
            return metadataFiles.get(0);
        }

        JqArray reflectionEntries() throws Exception {
            String json = Files.readString(singleMetadataFile());
            JqValue parsed = JqValues.parse(json);
            assertTrue(parsed instanceof JqObject, "root must be JSON object");
            JqValue refl = parsed.getField("reflection");
            assertTrue(refl instanceof JqArray, "reflection must be JSON array");
            return (JqArray) refl;
        }
    }

    private CompileResult compile(List<String> extraOptions, String[] classNames, String[] sources)
            throws Exception {
        Path out = Files.createTempDirectory(tempDir, "jjq-meta-");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<JavaFileObject> units = new ArrayList<>();
        for (int i = 0; i < classNames.length; i++) {
            String name = classNames[i];
            String src = sources[i];
            units.add(new SimpleJavaFileObject(
                    URI.create("string:///" + name.replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return src;
                }
            });
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<String> options = new ArrayList<>(List.of(
                "-d", out.toString(),
                "-classpath", System.getProperty("java.class.path")));
        options.addAll(extraOptions);
        var task = compiler.getTask(null, null, diagnostics, options, null, units);
        task.setProcessors(List.of(new JqMapperProcessor()));
        assertTrue(task.call(), diagnostics.getDiagnostics().toString());

        List<Path> metaFiles;
        Path metaRoot = out.resolve("META-INF/native-image");
        if (Files.exists(metaRoot)) {
            try (Stream<Path> walk = Files.walk(metaRoot)) {
                metaFiles = walk.filter(p -> p.getFileName().toString().equals("reachability-metadata.json"))
                        .sorted()
                        .toList();
            }
        } else {
            metaFiles = List.of();
        }
        return new CompileResult(out, metaFiles);
    }

    private static JqArray arr(JqValue v) {
        assertTrue(v instanceof JqArray, "expected JSON array, got " + v);
        return (JqArray) v;
    }

    private static JqObject findEntry(JqArray entries, String type, String condition) {
        for (int i = 0; i < entries.size(); i++) {
            JqObject obj = (JqObject) entries.get(i);
            String t = obj.get("type").asString(null);
            String c = obj.get("condition").getField("typeReached").asString(null);
            if (type.equals(t) && condition.equals(c)) {
                return obj;
            }
        }
        return null;
    }

    private static final String MAPPER_COND = ReachabilityMetadataGenerator.MAPPER_CONDITION;

    @Test
    void simpleRecordEmitsOnlyMappingInitConditionedOnMapper() throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.simple.User" },
                new String[] { """
                        package meta.simple;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        @JqMapped
                        public record User(String name, int age) {}
                        """ });

        Path metaFile = res.singleMetadataFile();
        String rel = res.outputDir().relativize(metaFile).toString().replace('\\', '/');
        assertTrue(rel.startsWith("META-INF/native-image/io.hyperfoil.tools/jjq-mapper-meta.simple-"),
                "unexpected path: " + rel);

        JqArray entries = res.reflectionEntries();
        assertEquals(1, entries.size(), "plain @JqMapped record needs only its mapping constructor");
        JqObject mapping = findEntry(entries, "meta.simple.User_JqMapping", MAPPER_COND);
        assertNotNull(mapping);
        assertEquals("<init>", arr(mapping.get("methods")).get(0).getField("name").asString(null));
        assertEquals(0, arr(arr(mapping.get("methods")).get(0).getField("parameterTypes")).size());
        assertNull(findEntry(entries, "meta.simple.User", MAPPER_COND),
                "zero-reflection record itself must not be registered");
    }

    @Test
    void nestedRecordUsesBinaryDollarNameAndUnderscoreForMapping() throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.nested.Outer" },
                new String[] { """
                        package meta.nested;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        public class Outer {
                            @JqMapped
                            public record Inner(String label) {}
                        }
                        """ });

        JqArray entries = res.reflectionEntries();
        JqObject mapping = findEntry(entries,
                "meta.nested.Outer_Inner_JqMapping", MAPPER_COND);
        assertNotNull(mapping, "nested mapping constructor must be registered");
    }

    @Test
    void pojoEmitsExactPrivateAndInheritedFieldHandles() throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.pojo.Base", "meta.pojo.Child" },
                new String[] { """
                        package meta.pojo;
                        import io.hyperfoil.tools.jjq.mapper.JqName;
                        public class Base {
                            @JqName("base_secret")
                            private String baseSecret;
                        }
                        """, """
                        package meta.pojo;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        import io.hyperfoil.tools.jjq.mapper.JqName;
                        @JqMapped
                        public class Child extends Base {
                            public String openField;
                            @JqName("own_secret")
                            private int ownSecret;
                        }
                        """ });

        JqArray entries = res.reflectionEntries();
        assertNotNull(findEntry(entries, "meta.pojo.Child_JqMapping", MAPPER_COND));

        JqObject ownFields = findEntry(entries, "meta.pojo.Child", "meta.pojo.Child_JqMapping");
        assertNotNull(ownFields);
        assertEquals(1, ((JqArray) ownFields.get("fields")).size(),
                "public openField needs no reflection handle");
        assertEquals("ownSecret", arr(ownFields.get("fields")).get(0).getField("name").asString(null));
        assertFalse(ownFields.has("allDeclaredFields"));
        assertFalse(ownFields.has("allDeclaredMethods"));

        JqObject baseFields = findEntry(entries, "meta.pojo.Base", "meta.pojo.Child_JqMapping");
        assertNotNull(baseFields, "inherited private field must be registered on declaring superclass");
        assertEquals("baseSecret", arr(baseFields.get("fields")).get(0).getField("name").asString(null));
    }

    @Test
    void plainAndAnnotatedEnumsRegisterMinimalMembers() throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.enums.Holder" },
                new String[] { """
                        package meta.enums;
                        import com.fasterxml.jackson.annotation.JsonCreator;
                        import com.fasterxml.jackson.annotation.JsonValue;
                        import io.hyperfoil.tools.jjq.mapper.JqEnum;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        import io.hyperfoil.tools.jjq.mapper.JqName;
                        @JqMapped
                        public record Holder(Plain plain, Bridged bridged, Renamed renamed) {
                            public enum Plain { A, B }
                            public enum Bridged {
                                X;
                                @JsonValue public String toWire() { return "x"; }
                                @JsonCreator public static Bridged fromWire(String s) { return X; }
                            }
                            @JqEnum
                            public enum Renamed {
                                @JqName("first-val") FIRST,
                                SECOND
                            }
                        }
                        """ });

        JqArray entries = res.reflectionEntries();

        JqObject plain = findEntry(entries, "meta.enums.Holder$Plain", MAPPER_COND);
        assertNotNull(plain);
        assertEquals(1, ((JqArray) plain.get("methods")).size());
        assertEquals("values", arr(plain.get("methods")).get(0).getField("name").asString(null));
        assertFalse(plain.has("fields"));
        assertFalse(plain.has("allDeclaredMethods"));

        JqObject bridged = findEntry(entries, "meta.enums.Holder$Bridged", MAPPER_COND);
        assertNotNull(bridged);
        JqArray bridgedMethods = (JqArray) bridged.get("methods");
        assertEquals(2, bridgedMethods.size());
        assertEquals("fromWire", bridgedMethods.get(0).getField("name").asString(null));
        assertEquals("java.lang.String",
                arr(bridgedMethods.get(0).getField("parameterTypes")).get(0).asString(null));
        assertEquals("toWire", bridgedMethods.get(1).getField("name").asString(null));
        assertFalse(bridged.has("fields"));

        JqObject renamed = findEntry(entries, "meta.enums.Holder$Renamed", MAPPER_COND);
        assertNotNull(renamed);
        assertEquals("values", arr(renamed.get("methods")).get(0).getField("name").asString(null));
        assertEquals(1, ((JqArray) renamed.get("fields")).size());
        assertEquals("FIRST", arr(renamed.get("fields")).get(0).getField("name").asString(null));
    }

    @Test
    void polymorphicFamiliesRegisterBaseMetadataSubtypeMappingsAndUnmappedSubtypes()
            throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.poly.Event" },
                new String[] { """
                        package meta.poly;
                        import io.hyperfoil.tools.jjq.mapper.JqKey;
                        import io.hyperfoil.tools.jjq.mapper.JqKeys;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        import io.hyperfoil.tools.jjq.mapper.JqType;
                        @JqMapped
                        public record Event(Tag tag, Payload payload, UnmappedNested note) {
                            @JqType
                            public sealed interface Tag permits MappedTag, UnmappedTag {}
                            @JqMapped
                            public record MappedTag(String k) implements Tag {}
                            public record UnmappedTag(int n) implements Tag {}

                            @JqKeys(@JqKey(value = "msg", type = MsgPayload.class))
                            public sealed interface Payload permits MsgPayload {}
                            @JqMapped
                            public record MsgPayload(String msg) implements Payload {}

                            public record UnmappedNested(String text) {}
                        }
                        """ });

        JqArray entries = res.reflectionEntries();

        // @JqType base: class metadata only
        JqObject tagBase = findEntry(entries, "meta.poly.Event$Tag", MAPPER_COND);
        assertNotNull(tagBase);
        assertFalse(tagBase.has("methods"));
        assertFalse(tagBase.has("fields"));
        assertFalse(tagBase.has("allDeclaredMethods"));

        // Mapped subtype mapping
        assertNotNull(findEntry(entries,
                "meta.poly.Event_MappedTag_JqMapping", MAPPER_COND));

        // Unmapped subtype with full reflection
        JqObject unmappedTag = findEntry(entries, "meta.poly.Event$UnmappedTag", MAPPER_COND);
        assertNotNull(unmappedTag);
        assertTrue(unmappedTag.get("allDeclaredConstructors").asBoolean(false));
        assertTrue(unmappedTag.get("allDeclaredMethods").asBoolean(false));
        assertTrue(unmappedTag.get("allDeclaredFields").asBoolean(false));

        // @JqKeys base + mapped subtype
        assertNotNull(findEntry(entries, "meta.poly.Event$Payload", MAPPER_COND));
        assertNotNull(findEntry(entries,
                "meta.poly.Event_MsgPayload_JqMapping", MAPPER_COND));

        // Unmapped nested concrete record gets full reflection
        JqObject unmappedNested = findEntry(entries,
                "meta.poly.Event$UnmappedNested", MAPPER_COND);
        assertNotNull(unmappedNested);
        assertTrue(unmappedNested.get("allDeclaredFields").asBoolean(false));
    }

    @Test
    void reflectionOnlyAndGenericMappedTypesEmitFullReflection() throws Exception {
        CompileResult res = compile(List.of(),
                new String[] { "meta.refl.Models" },
                new String[] { """
                        package meta.refl;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        import io.hyperfoil.tools.jjq.mapper.JqRawValue;
                        public class Models {
                            @JqMapped
                            public record Box<T>(T value) {}
                            @JqMapped
                            public record RawHolder(@JqRawValue String raw) {}
                        }
                        """ });

        JqArray entries = res.reflectionEntries();
        JqObject box = findEntry(entries, "meta.refl.Models$Box", MAPPER_COND);
        assertNotNull(box);
        assertTrue(box.get("allDeclaredConstructors").asBoolean(false));
        assertTrue(box.get("allDeclaredFields").asBoolean(false));

        JqObject raw = findEntry(entries, "meta.refl.Models$RawHolder", MAPPER_COND);
        assertNotNull(raw);
        assertTrue(raw.get("allDeclaredConstructors").asBoolean(false));
        assertTrue(raw.get("allDeclaredFields").asBoolean(false));
    }

    @Test
    void processorOptionsControlDisableCustomPathAndDeterministicSlugs() throws Exception {
        String[] names = { "meta.opt.Item" };
        String[] src = { """
                package meta.opt;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record Item(String id) {}
                """ };

        // Disabled via -Ajjq.nativeImage.metadata=false
        CompileResult disabled = compile(List.of("-Ajjq.nativeImage.metadata=false"), names, src);
        assertTrue(disabled.metadataFiles().isEmpty(), "metadata must not be emitted when disabled");

        // Custom path via -Ajjq.nativeImage.metadataPath=...
        String custom = "META-INF/native-image/com.acme/demo/reachability-metadata.json";
        CompileResult customRes = compile(
                List.of("-Ajjq.nativeImage.metadataPath=" + custom), names, src);
        assertEquals(custom,
                customRes.outputDir().relativize(customRes.singleMetadataFile())
                        .toString().replace('\\', '/'));

        // Deterministic across rebuilds, distinct across different modules
        CompileResult run1 = compile(List.of(), names, src);
        CompileResult run2 = compile(List.of(), names, src);
        String rel1 = run1.outputDir().relativize(run1.singleMetadataFile()).toString();
        String rel2 = run2.outputDir().relativize(run2.singleMetadataFile()).toString();
        assertEquals(rel1, rel2, "path must be deterministic across identical builds");
        assertEquals(Files.readString(run1.singleMetadataFile()),
                Files.readString(run2.singleMetadataFile()),
                "JSON contents must be byte-identical across identical builds");

        CompileResult other = compile(List.of(),
                new String[] { "meta.opt.OtherItem" },
                new String[] { """
                        package meta.opt;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        @JqMapped
                        public record OtherItem(String id) {}
                        """ });
        String relOther = other.outputDir().relativize(other.singleMetadataFile()).toString();
        assertNotEquals(rel1, relOther,
                "distinct model sets in same package must not collide in fat JARs");
    }
}
