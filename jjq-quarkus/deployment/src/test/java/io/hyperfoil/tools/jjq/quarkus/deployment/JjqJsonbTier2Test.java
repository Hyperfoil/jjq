package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.JsonbBoxed;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbBoxedAdapter;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbRich;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbRichResource;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbRichValue;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbRichValueAdapter;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbVisibilityPojo;
import io.quarkus.test.QuarkusExtensionTest;

/** JSON-B @JsonbTypeAdapter and @JsonbNumberFormat work through the bridge. */
class JjqJsonbTier2Test {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    JsonbRich.class, JsonbRichValue.class,
                    JsonbRichValueAdapter.class, JsonbRichResource.class,
                    JsonbBoxed.class, JsonbBoxedAdapter.class,
                    JsonbVisibilityPojo.class, JsonbVisibilityPojo.MethodsOnly.class));

    @Test
    void classLevelAdapterRoundTripsWithoutDirectReaderBypass() {
        given()
                .contentType("application/json")
                .body("\"7c\"")
                .when().post("/jsonb-rich/boxed")
                .then()
                .statusCode(200)
                .body(equalTo("\"7c\""));
    }

    @Test
    void visibilityStrategyIsNotBypassedByDirectReader() {
        given()
                .contentType("application/json")
                .body("{\"value\":\"next\"}")
                .when().post("/jsonb-rich/visible")
                .then()
                .statusCode(200)
                .body("value", equalTo("get:set:next"));
    }

    @Test
    void adapterAndNumberFormatRoundTrip() {
        given()
                .contentType("application/json")
                .body("{\"value\":\"150c\",\"amount\":\"12.30\"}")
                .when().post("/jsonb-rich")
                .then()
                .statusCode(200)
                .body("value", equalTo("150c"))
                .body("amount", equalTo("12.30"));
    }
}
