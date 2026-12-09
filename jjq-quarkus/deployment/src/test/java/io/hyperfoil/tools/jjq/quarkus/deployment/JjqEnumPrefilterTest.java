package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.jboss.jandex.DotName;
import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;

import io.hyperfoil.tools.jjq.mapper.JqEnum;
import io.hyperfoil.tools.jjq.mapper.JqName;

/**
 * Pins for the Jandex pre-filter ahead of {@code Class.forName} in
 * {@code discoverEnumBindings} (issue #279): every handler-relevant
 * annotation target — class, method, parameter, field — must be visible
 * through the class info, and an unannotated enum must be skipped (never
 * classloaded).
 */
class JjqEnumPrefilterTest {

    enum Plain { A, B }

    @JqEnum
    enum Lenient { A }

    enum WireNamed {
        @JsonProperty("w-a") A,
        @JqName("j-b") B
    }

    enum Accessor {
        A;
        @JsonValue
        public String wire() {
            return "a";
        }
    }

    /** Parameter-target only: no other relevant annotation anywhere. */
    enum ParamOnly {
        A;
        static ParamOnly of(@JsonProperty("v") String v) {
            return A;
        }
    }

    enum ParamAnnotated {
        A;
        @JsonCreator
        static ParamAnnotated of(@JsonProperty("v") String v) {
            return A;
        }
    }

    private static final Set<DotName> NAMES = Set.of(
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqEnum"),
            DotName.createSimple("io.hyperfoil.tools.jjq.mapper.JqName"),
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonProperty"),
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonValue"),
            DotName.createSimple("com.fasterxml.jackson.annotation.JsonCreator"));

    private static boolean carries(Class<?> type) throws java.io.IOException {
        return JjqProcessor.carriesAnyAnnotation(
                Index.of(type).getClassByName(DotName.createSimple(type.getName())), NAMES);
    }

    @Test
    void unannotatedEnumsAreSkipped() throws java.io.IOException {
        assertFalse(carries(Plain.class), "no relevant annotation anywhere: never classload");
    }

    @Test
    void everyAnnotationTargetMatches() throws java.io.IOException {
        assertTrue(carries(Lenient.class), "class-level @JqEnum");
        assertTrue(carries(WireNamed.class), "constant-field @JsonProperty and @JqName");
        assertTrue(carries(Accessor.class), "method-level @JsonValue");
        // Parameter target in isolation: no other relevant annotation on
        // the class, so only parameter visibility can produce the match.
        assertTrue(JjqProcessor.carriesAnyAnnotation(
                        Index.of(ParamOnly.class)
                                .getClassByName(DotName.createSimple(ParamOnly.class.getName())),
                        Set.of(DotName.createSimple("com.fasterxml.jackson.annotation.JsonProperty"))),
                "parameter-level @JsonProperty alone");
        assertTrue(carries(ParamAnnotated.class), "method @JsonCreator plus parameter @JsonProperty");
    }
}
