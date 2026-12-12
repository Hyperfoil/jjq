package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.Alias;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedMapped;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedMapped_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.BridgeAddingCustomizer;
import io.hyperfoil.tools.jjq.quarkus.test.HighPriorityCustomizer;
import io.hyperfoil.tools.jjq.quarkus.test.LenientCustomizer;
import io.hyperfoil.tools.jjq.quarkus.test.LowPriorityCustomizer;
import io.hyperfoil.tools.jjq.quarkus.test.ManualAliasBridge;
import io.hyperfoil.tools.jjq.quarkus.test.NamingPojo;
import io.hyperfoil.tools.jjq.quarkus.test.OrderRecorder;
import io.hyperfoil.tools.jjq.quarkus.test.PrettyCustomizer;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * {@code JqMapperCustomizer} beans run once against the extension mapper,
 * in descending priority order, after the baked {@code quarkus.jjq.*}
 * configuration (issue #295).
 */
class JjqMapperCustomizerTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(OrderRecorder.class,
                    PrettyCustomizer.class, LenientCustomizer.class,
                    HighPriorityCustomizer.class, LowPriorityCustomizer.class,
                    BridgeAddingCustomizer.class, ManualAliasBridge.class,
                    Alias.class, AliasedMapped.class, AliasedMapped_JqMapping.class,
                    NamingPojo.class))
            .overrideConfigKey("quarkus.jjq.fail-on-unknown-properties", "true");

    @Inject
    JqMapper mapper;

    @Inject
    OrderRecorder recorder;

    @Test
    void customizerChangesTheApplicationMapper() {
        String json = mapper.toJson(Map.of("a", 1));
        assertTrue(json.contains("\n"), "PrettyCustomizer should have enabled indentation");
    }

    @Test
    void customizersRunInDescendingPriorityOrder() {
        assertEquals(List.of("high", "low"), recorder.order());
    }

    @Test
    void customizerAddedBridgeDisablesStaticBakes() {
        // AliasedMapped_JqMapping bakes the Java field name, but the
        // customizer registers a bridge after the producer ran; the mapper
        // must fall back to reflection and honor @Alias.
        assertEquals(new AliasedMapped("x"),
                mapper.fromJson("{\"mapped_wire\":\"x\"}", AliasedMapped.class));
        assertTrue(mapper.toJson(new AliasedMapped("x"))
                .replace(" ", "").replace("\n", "")
                .contains("\"mapped_wire\":\"x\""));
    }

    @Test
    void customizerOverridesBakedConfiguration() {
        // quarkus.jjq.fail-on-unknown-properties=true is applied first; the
        // LenientCustomizer runs afterwards and turns it back off.
        NamingPojo value = mapper.fromJson(
                "{\"firstName\":\"ann\",\"lastName\":\"lee\",\"unknown\":1}",
                NamingPojo.class);
        assertEquals("ann", value.firstName());
        assertEquals("lee", value.lastName());
    }
}
