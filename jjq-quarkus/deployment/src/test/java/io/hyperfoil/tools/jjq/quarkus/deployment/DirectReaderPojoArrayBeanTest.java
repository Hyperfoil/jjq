package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.DirectPojo;
import io.hyperfoil.tools.jjq.quarkus.test.DirectPojoArrayResource;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Augmentation wiring for top-level array readers (issue #7):
 * {@code X[]} request bodies with an eligible element type get a
 * registered array reader keyed by the element class, the REST layer
 * routes the body through it element-by-element into a typed array
 * without a tree, and REST behavior (including binding errors) is
 * unchanged.
 */
class DirectReaderPojoArrayBeanTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DirectPojo.class,
                    DirectPojoArrayResource.class))
            .overrideConfigKey("quarkus.jjq.direct-readers", "true");

    @Inject
    JqMapper mapper;

    @Test
    void arrayRequestTypeHasRegisteredArrayReader() {
        DirectReader<DirectPojo[]> reader = mapper.directArrayReaderFor(DirectPojo.class);
        assertNotNull(reader);
        assertEquals(DirectPojo[].class, reader.type());
    }

    @Test
    void strictTypeEntryRoutesThroughTheArrayReader() {
        DirectReader<DirectPojo[]> reader = mapper.directArrayReaderFor(DirectPojo.class);
        DirectPojo expected = new DirectPojo();
        expected.setName("ann");
        expected.setAge(3);
        DirectPojo[] decoded = mapper.fromJsonStrict(
                "[{\"name\":\"ann\",\"age\":3}]".getBytes(StandardCharsets.UTF_8),
                DirectPojo[].class);
        assertArrayEquals(new DirectPojo[]{expected}, decoded);
        // The same document drives the reader directly.
        assertArrayEquals(new DirectPojo[]{expected}, reader.read(
                "[{\"name\":\"ann\",\"age\":3}]".getBytes(StandardCharsets.UTF_8), mapper));
    }

    @Test
    void restRoundTripIsUnchanged() {
        given()
                .contentType("application/json")
                .body("[{\"name\":\"bob\",\"age\":7},{\"name\":\"ann\",\"age\":3,\"score\":null}]")
                .when().post("/direct-pojo-array/echo")
                .then()
                .statusCode(200)
                .body("[0].name", equalTo("bob"))
                .body("[0].age", equalTo(7))
                .body("[1].name", equalTo("ann"))
                .body("[1].score", equalTo(null));
    }
}
