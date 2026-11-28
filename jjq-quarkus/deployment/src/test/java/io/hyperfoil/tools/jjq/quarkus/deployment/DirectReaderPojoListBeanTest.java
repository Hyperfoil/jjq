package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.DirectPojo;
import io.hyperfoil.tools.jjq.quarkus.test.DirectPojoListResource;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Augmentation wiring for top-level list readers (issue #7):
 * {@code List<X>} request bodies with an eligible element type get a
 * registered list reader keyed by the element class, the REST layer
 * routes the body through it element-by-element without a tree, and
 * REST behavior (including binding errors) is unchanged.
 */
class DirectReaderPojoListBeanTest {

    /** Generic type token for {@code List<DirectPojo>} lookups. */
    private static final Type DIRECT_POJO_LIST = new ParameterizedType() {
        @Override
        public Type[] getActualTypeArguments() { return new Type[]{DirectPojo.class}; }
        @Override
        public Type getRawType() { return List.class; }
        @Override
        public Type getOwnerType() { return null; }
    };

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DirectPojo.class,
                    DirectPojoListResource.class))
            .overrideConfigKey("quarkus.jjq.direct-readers", "true");

    @Inject
    JqMapper mapper;

    @Test
    void listRequestTypeHasRegisteredListReader() {
        DirectReader<List<DirectPojo>> reader = mapper.directListReaderFor(DirectPojo.class);
        assertNotNull(reader);
        assertEquals(List.class, reader.type());
    }

    @Test
    void strictTypeEntryRoutesThroughTheListReader() {
        DirectReader<List<DirectPojo>> reader = mapper.directListReaderFor(DirectPojo.class);
        DirectPojo expected = new DirectPojo();
        expected.setName("ann");
        expected.setAge(3);
        List<DirectPojo> decoded = mapper.fromJsonStrict(
                "[{\"name\":\"ann\",\"age\":3}]".getBytes(StandardCharsets.UTF_8),
                DIRECT_POJO_LIST);
        assertEquals(List.of(expected), decoded);
        // The same document drives the reader directly.
        assertEquals(List.of(expected), reader.read(
                "[{\"name\":\"ann\",\"age\":3}]".getBytes(StandardCharsets.UTF_8), mapper));
    }

    @Test
    void restRoundTripIsUnchanged() {
        given()
                .contentType("application/json")
                .body("[{\"name\":\"bob\",\"age\":7},{\"name\":\"ann\",\"age\":3,\"score\":null}]")
                .when().post("/direct-pojo-list/echo")
                .then()
                .statusCode(200)
                .body("[0].name", equalTo("bob"))
                .body("[0].age", equalTo(7))
                .body("[1].name", equalTo("ann"))
                .body("[1].score", equalTo(null));
    }
}
