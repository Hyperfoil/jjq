package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.KeyPolyConfig;
import io.hyperfoil.tools.jjq.mapper.PolyConfig;

/**
 * Codegen coverage for large polymorphic families (issue #287): the
 * producer must not fall back to fixed-arity {@code Map.of}/{@code List.of}
 * overloads capped at ten entries. The emitted bytes are loaded, linked
 * and invoked — mere emission would prove neither bytecode validity nor
 * runtime dispatch for the eleventh entry.
 */
class PolyFamilyCodegenTest {

    public interface Base {
    }

    public static class Sub0 implements Base {
    }

    public static class Sub1 implements Base {
    }

    public static class Sub2 implements Base {
    }

    public static class Sub3 implements Base {
    }

    public static class Sub4 implements Base {
    }

    public static class Sub5 implements Base {
    }

    public static class Sub6 implements Base {
    }

    public static class Sub7 implements Base {
    }

    public static class Sub8 implements Base {
    }

    public static class Sub9 implements Base {
    }

    public static class Sub10 implements Base {
    }

    private static final List<Class<? extends Base>> SUBTYPES = List.of(
            Sub0.class, Sub1.class, Sub2.class, Sub3.class, Sub4.class, Sub5.class,
            Sub6.class, Sub7.class, Sub8.class, Sub9.class, Sub10.class);

    /** Defines generated classes outside this package without reflection shortcuts. */
    private static final class BytesClassLoader extends ClassLoader {
        BytesClassLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String binaryName, byte[] bytes) {
            return defineClass(binaryName, bytes, 0, bytes.length);
        }
    }

    private static JqMapper produceMapper(Map<Class<?>, PolyConfig> polyFamilies,
            Map<Class<?>, KeyPolyConfig> keyFamilies) throws Exception {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateMapperProducer((name, data) -> classes.put(name, data),
                List.of(), false, List.of(), List.of(), List.of(),
                Map.of(), Map.of(), polyFamilies, keyFamilies, false);
        byte[] bytes = classes.get("io/hyperfoil/tools/jjq/quarkus/generated/JjqMapperProducer.class");
        assertNotNull(bytes, "generated producer class should be emitted");
        Class<?> producer = new BytesClassLoader(PolyFamilyCodegenTest.class.getClassLoader())
                .define("io.hyperfoil.tools.jjq.quarkus.generated.JjqMapperProducer", bytes);
        Object instance = producer.getDeclaredConstructor().newInstance();
        return (JqMapper) producer.getMethod("produceMapper").invoke(instance);
    }

    @Test
    void discriminatorFamilyBeyondTenSubtypesBindsEleventh() throws Exception {
        Map<String, Class<?>> subtypes = new LinkedHashMap<>();
        for (int i = 0; i < SUBTYPES.size(); i++) {
            subtypes.put("s" + i, SUBTYPES.get(i));
        }
        PolyConfig config = new PolyConfig("kind", subtypes);

        JqMapper mapper = produceMapper(Map.of(Base.class, config), Map.of());

        Base bound = mapper.fromJson("{\"kind\":\"s10\"}", Base.class);
        assertEquals(Sub10.class, bound.getClass());
        assertEquals(Sub0.class,
                mapper.fromJson("{\"kind\":\"s0\"}", Base.class).getClass());
    }

    @Test
    void keyPresenceFamilyBeyondTenRulesBindsEleventh() throws Exception {
        List<KeyPolyConfig.KeyRule> rules = new ArrayList<>();
        for (int i = 0; i < SUBTYPES.size(); i++) {
            rules.add(new KeyPolyConfig.KeyRule("k" + i, SUBTYPES.get(i)));
        }
        KeyPolyConfig config = new KeyPolyConfig(rules, Sub0.class);

        JqMapper mapper = produceMapper(Map.of(), Map.of(Base.class, config));

        Base bound = mapper.fromJson("{\"k10\":1}", Base.class);
        assertEquals(Sub10.class, bound.getClass());
        assertEquals(Sub0.class, mapper.fromJson("{}", Base.class).getClass());
        assertTrue(bound instanceof Base);
    }
}
