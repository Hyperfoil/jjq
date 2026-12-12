package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.quarkus.test.EmptyPojo;
import io.hyperfoil.tools.jjq.quarkus.test.JqValueResource;
import io.hyperfoil.tools.jjq.quarkus.test.Level;
import io.hyperfoil.tools.jjq.quarkus.test.PrimitivePojo;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Binding-side {@code quarkus.jjq.*} parity with the mapper builder options
 * landed in #294 (issue #295).
 */
class JjqBindingConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(Level.class, PrimitivePojo.class,
                    EmptyPojo.class, JqValueResource.class))
            .overrideConfigKey("quarkus.jjq.accept-case-insensitive-enums", "true")
            .overrideConfigKey("quarkus.jjq.fail-on-null-for-primitives", "true")
            .overrideConfigKey("quarkus.jjq.fail-on-empty-beans", "true")
            .overrideConfigKey("quarkus.jjq.duplicate-key-policy", "keep-last");

    @Inject
    JqMapper mapper;

    @Test
    void caseInsensitiveEnums() {
        assertEquals(Level.HIGH, mapper.fromJson("\"high\"", Level.class));
    }

    @Test
    void nullForPrimitivesFails() {
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("{\"count\":null}", PrimitivePojo.class));
    }

    @Test
    void emptyBeansFail() {
        assertThrows(JqMapperException.class, () -> mapper.toJson(new EmptyPojo()));
    }

    @Test
    void duplicateKeysKeepLast() {
        PrimitivePojo value = mapper.fromJsonStrict(
                "{\"count\":1,\"count\":2}", PrimitivePojo.class);
        assertEquals(2, value.count());
    }

    @Test
    void duplicateKeysKeepLastForRawJqValueBodies() {
        given()
                .contentType("application/json")
                .body("{\"a\":1,\"a\":2}")
                .when().post("/jvalue")
                .then()
                .statusCode(200)
                .body("a", equalTo(2));
    }
}
