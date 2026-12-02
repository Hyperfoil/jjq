package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.DirectEligible;
import io.hyperfoil.tools.jjq.quarkus.test.DirectEligible_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.DirectNested;
import io.hyperfoil.tools.jjq.quarkus.test.DirectNested_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.DirectReaderResource;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Augmentation wiring for direct readers with the opt-in flag enabled
 * (issue #173): eligible request types get a registered reader that
 * constructs through the specialized route, ineligible types keep the
 * existing path, and REST behavior is unchanged (dispatch is issue #174).
 */
class DirectReaderEnabledBeanTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DirectEligible.class,
                    DirectEligible_JqMapping.class,
                    DirectNested.class,
                    DirectNested_JqMapping.class,
                    DirectReaderResource.class))
            .overrideConfigKey("quarkus.jjq.direct-readers", "true");

    @Inject
    JqMapper mapper;

    @Test
    void eligibleRequestTypeHasRegisteredReader() {
        DirectReader<DirectEligible> reader = mapper.directReaderFor(DirectEligible.class);
        assertNotNull(reader);
        assertEquals(DirectEligible.class, reader.type());
        // DirectEligible_JqMapping was produced by jjq-mapper-processor with an
        // inline _DirectReader — JjqProcessor reuses it instead of emitting a
        // duplicate DirectEligible_DirectReader class.
        org.junit.jupiter.api.Assertions.assertTrue(
                reader.getClass().getName().contains("_JqMapping$"),
                "expected reused compile-time direct reader, got " + reader.getClass().getName());
    }

    @Test
    void registeredReaderConstructsThroughTheSpecializedRoute() {
        DirectReader<DirectEligible> reader = mapper.directReaderFor(DirectEligible.class);
        assertEquals(new DirectEligible("ann", 3), reader.read(
                "{\"name\":\"ann\",\"age\":3}".getBytes(StandardCharsets.UTF_8), mapper));
        assertEquals(new DirectEligible("ann", 3), reader.read(
                "{\"age\":3,\"name\":\"ann\"}".getBytes(StandardCharsets.UTF_8), mapper));
    }

    @Test
    void registeredReaderFallsBackOnCoercion() {
        DirectReader<DirectEligible> reader = mapper.directReaderFor(DirectEligible.class);
        try {
            reader.read("{\"name\":42,\"age\":3}".getBytes(StandardCharsets.UTF_8), mapper);
            fail("expected fallback");
        } catch (DirectReadFallbackException e) {
            // The existing path then binds the coercion exactly as today.
            assertEquals(new DirectEligible("42", 3), mapper.fromJqValue(
                    io.hyperfoil.tools.jjq.value.JqValues.parseStrict(
                            "{\"name\":42,\"age\":3}".getBytes(StandardCharsets.UTF_8)),
                    DirectEligible.class));
        }
    }

    @Test
    void nestedRequestTypeGetsAReader() {
        // Nested eligible types (issue #7): DirectNested's DirectEligible
        // field is recursively eligible, so the nested request type now has
        // a reader that decodes both levels directly.
        DirectReader<DirectNested> reader = mapper.directReaderFor(DirectNested.class);
        assertNotNull(reader);
        assertEquals(DirectNested.class, reader.type());
        assertEquals(new DirectNested(new DirectEligible("ann", 3), "hi"), reader.read(
                "{\"inner\":{\"name\":\"ann\",\"age\":3},\"note\":\"hi\"}"
                        .getBytes(StandardCharsets.UTF_8), mapper));
        // Nested fallback shapes keep the tree path's outcomes.
        try {
            reader.read("{\"inner\":{\"name\":42},\"note\":\"hi\"}"
                    .getBytes(StandardCharsets.UTF_8), mapper);
            fail("expected fallback");
        } catch (DirectReadFallbackException e) {
            assertEquals(new DirectNested(new DirectEligible("42", 0), "hi"),
                    mapper.fromJqValue(io.hyperfoil.tools.jjq.value.JqValues.parseStrict(
                            "{\"inner\":{\"name\":42},\"note\":\"hi\"}"
                                    .getBytes(StandardCharsets.UTF_8)), DirectNested.class));
        }
    }

    @Test
    void restBehaviorIsUnchanged() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"age\":3}")
                .when().post("/direct/eligible")
                .then()
                .statusCode(200)
                .body("name", equalTo("ann"))
                .body("age", equalTo(3));
        given()
                .contentType("application/json")
                .body("{\"inner\":{\"name\":\"ann\",\"age\":3},\"note\":\"hi\"}")
                .when().post("/direct/nested")
                .then()
                .statusCode(200)
                .body("note", equalTo("hi"));
    }

    @Test
    void restErrorsMatchTheExistingPath() {
        // Malformed JSON stays a parse error.
        given()
                .contentType("application/json")
                .body("{\"name\":")
                .when().post("/direct/eligible")
                .then()
                .statusCode(400);
        // Trailing content stays a parse error.
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"age\":3} trailing")
                .when().post("/direct/eligible")
                .then()
                .statusCode(400);
        // Duplicate keys stay a parse error.
        given()
                .contentType("application/json")
                .body("{\"name\":\"a\",\"name\":\"b\",\"age\":3}")
                .when().post("/direct/eligible")
                .then()
                .statusCode(400);
        // Coercion failures fall back and stay binding errors.
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"age\":{}}")
                .when().post("/direct/eligible")
                .then()
                .statusCode(400);
        // Unknown properties stay ignored by default.
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"age\":3,\"bogus\":1}")
                .when().post("/direct/eligible")
                .then()
                .statusCode(200)
                .body("name", equalTo("ann"));
    }
}
