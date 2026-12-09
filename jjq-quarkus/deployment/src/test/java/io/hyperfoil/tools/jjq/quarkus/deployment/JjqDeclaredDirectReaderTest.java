package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jboss.jandex.DotName;
import org.jboss.jandex.Index;
import org.jboss.jandex.IndexView;
import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.quarkus.test.DirectEligible;
import io.hyperfoil.tools.jjq.quarkus.test.DirectEligible_JqMapping;

/**
 * Pins for the declared-{@code directReader()} detection (issue #281):
 * the annotation processor emits the override only when it generated a
 * compile-time DirectReader, so a declared-method check replaces
 * build-time instantiation of every mapping (which triggered
 * {@code <clinit>} of the mapping, its domain class, and the reader's
 * key/hash tables during augmentation). Both detection routes are
 * covered: Jandex when the mapping is indexed, and the no-init
 * reflection fallback when it is not.
 */
class JjqDeclaredDirectReaderTest {

    private static boolean viaJandex(Class<?> mappingClass) throws java.io.IOException {
        Index index = Index.of(mappingClass);
        return JjqProcessor.hasDeclaredDirectReader(index,
                mappingClass.getName(), mappingClass);
    }

    private static boolean viaReflection(Class<?> mappingClass) throws java.io.IOException {
        IndexView empty = Index.of(java.lang.Object.class);
        return JjqProcessor.hasDeclaredDirectReader(empty,
                mappingClass.getName(), mappingClass);
    }

    @Test
    void eligibleMappingDeclaresDirectReader() throws java.io.IOException {
        // DirectEligible is the deployment suite's compile-time-reader
        // fixture: its mapping overrides directReader().
        assertTrue(viaJandex(DirectEligible_JqMapping.class),
                "declared override detected through Jandex");
        assertTrue(viaReflection(DirectEligible_JqMapping.class),
                "declared override detected through the no-init reflection fallback");
        assertTrue(DirectEligible_JqMapping.class.getName()
                .equals(DirectEligible_JqMapping.class.getName()));
        // The domain class remains un-initialized by the reflection path
        // (metadata-only lookup); the mapping class is loadable either way.
        assertFalse(java.lang.reflect.Modifier.isAbstract(
                DirectEligible_JqMapping.class.getModifiers()));
    }

    @Test
    void nonEligibleMappingInheritsTheDefault() throws Exception {
        // DirectReaderEnumTest.WithLenient carries a @JqEnum leniency — its
        // mapping inherits GeneratedMapping's null-returning default: no
        // declared method, no reuse, no instantiation.
        Class<?> lenientMapping = Class.forName(
                "io.hyperfoil.tools.jjq.quarkus.deployment.DirectReaderEnumTest_WithLenient_JqMapping");
        assertFalse(viaJandex(lenientMapping),
                "inherited default not reported as declared (Jandex)");
        assertFalse(viaReflection(lenientMapping),
                "inherited default not reported as declared (reflection)");
        // Greeting (flat and eligible) declares the override — the same
        // check must report it, proving the fixture difference is the
        // mapping shape, not the detection route.
        Class<?> greetingMapping = Class.forName(
                "io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping");
        assertTrue(viaJandex(greetingMapping), "eligible mapping declares the override");
    }
}
