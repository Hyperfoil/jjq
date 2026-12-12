package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.quarkus.test.Alias;
import io.hyperfoil.tools.jjq.quarkus.test.AliasedBean;
import io.hyperfoil.tools.jjq.quarkus.test.ServiceAliasBridge;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * An {@code AnnotationBridge} registered through {@code META-INF/services}
 * is discovered during augmentation and baked into the producer, without
 * being a CDI bean (issue #295).
 */
class JjqServiceBridgeTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar
                    .addClasses(Alias.class, ServiceAliasBridge.class, AliasedBean.class)
                    .addAsResource(new StringAsset(ServiceAliasBridge.class.getName()),
                            "META-INF/services/" + AnnotationBridge.class.getName()));

    @Inject
    JqMapper mapper;

    @Test
    void serviceLoaderBridgeRenames() {
        assertEquals(new AliasedBean("x"),
                mapper.fromJson("{\"wire_name\":\"x\"}", AliasedBean.class));
        assertEquals("{\"wire_name\":\"x\"}", mapper.toJson(new AliasedBean("x")));
    }
}
