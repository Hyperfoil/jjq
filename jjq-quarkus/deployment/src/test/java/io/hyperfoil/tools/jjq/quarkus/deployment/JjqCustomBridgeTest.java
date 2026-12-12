package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.quarkus.test.Alias;
import io.hyperfoil.tools.jjq.quarkus.test.AliasBridge;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedBean;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedMapped;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedMapped_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * An {@code AnnotationBridge} supplied as a CDI bean is registered on the
 * application mapper even though the build-time generator never saw it
 * (issue #295).
 */
class JjqCustomBridgeTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar
                    .addClasses(Alias.class, AliasBridge.class, AliasedBean.class,
                            AliasedMapped.class, AliasedMapped_JqMapping.class)
                    // The same bridge is also a ServiceLoader provider: the
                    // @ApplicationScoped CDI proxy must unwrap to the class
                    // name already baked by the producer (issue #295 review).
                    .addAsResource(new StringAsset(AliasBridge.class.getName()),
                            "META-INF/services/" + AnnotationBridge.class.getName()));

    @Inject
    JqMapper mapper;

    @Test
    void customBridgeRenamesOnDeserialization() {
        assertEquals(new AliasedBean("x"),
                mapper.fromJson("{\"wire_name\":\"x\"}", AliasedBean.class));
    }

    @Test
    void customBridgeRenamesOnSerialization() {
        assertEquals("{\"wire_name\":\"x\"}", mapper.toJson(new AliasedBean("x")));
    }

    @Test
    void customBridgeWinsOverGeneratedMapping() {
        // AliasedMapped_JqMapping was produced by the annotation processor,
        // which cannot see Alias. The custom bridge must disable that bake
        // instead of silently emitting the Java field name.
        assertEquals(new AliasedMapped("x"),
                mapper.fromJson("{\"mapped_wire\":\"x\"}", AliasedMapped.class));
        assertEquals("{\"mapped_wire\":\"x\"}", mapper.toJson(new AliasedMapped("x")));
    }
}
