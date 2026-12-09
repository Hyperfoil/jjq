package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.TypeToken;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Generic wrapper beans over REST and the mapper (issue #283): a
 * {@code Page<Order>} request/response entity (plain record, no
 * {@code @JqMapped}) and a generic {@code @JqMapped} box bind their type
 * variables through the parameterized entity types — typed element access
 * on the server and typed mapper reads, no {@code LinkedHashMap} erosion.
 */
class JjqGenericBeanRestTest {

    public record Order(String id, int qty) {}

    public record Page<T>(List<T> items, long total) {}

    @JqMapped
    public record Box<T>(T value, String name) {}

    @Path("/generic")
    public static class GenericResource {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Page<Order> echoPage(Page<Order> page) {
            // Typed access INSIDE the endpoint (issue #283 review): an
            // untyped LinkedHashMap element would throw here before the
            // response serializes, pinning typed binding over HTTP.
            Order first = page.items().get(0);
            return new Page<>(List.of(new Order(first.id() + "-typed", first.qty())), page.total());
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Order.class, Page.class, Box.class, GenericResource.class));

    @Inject
    JqMapper mapper;

    @Test
    void pageOfOrdersRoundTripsTypedThroughHttp() {
        // The request body carries the ParameterizedType Page<Order> from
        // the resource signature: items bind as Order, the response
        // serializes them back.
        given()
                .contentType("application/json")
                .body("{\"items\":[{\"id\":\"o1\",\"qty\":3},{\"id\":\"o2\",\"qty\":5}],\"total\":2}")
                .when().post("/generic")
                .then()
                .statusCode(200)
                .body("total", equalTo(2))
                .body("items[0].id", equalTo("o1-typed"))
                .body("items[0].qty", equalTo(3));
    }

    @Test
    void genericMappedBoxBindsTypedThroughTheMapper() {
        // The processor declined Box<T>'s generated mapping (issue #283);
        // the reflection path binds T per call through TypeToken.
        Box<Order> box = mapper.fromJson(
                "{\"value\":{\"id\":\"o1\",\"qty\":3},\"name\":\"n\"}",
                new TypeToken<Box<Order>>() {}.getType());
        assertEquals(new Order("o1", 3), box.value());
        // And serializes back from the runtime type.
        assertEquals("{\"value\":{\"id\":\"o1\",\"qty\":3},\"name\":\"n\"}", mapper.toJson(box));
    }
}
