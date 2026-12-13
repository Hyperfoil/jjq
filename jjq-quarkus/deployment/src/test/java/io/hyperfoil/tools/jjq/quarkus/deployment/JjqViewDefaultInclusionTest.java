package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.ViewResource;
import io.hyperfoil.tools.jjq.quarkus.test.Views;
import io.hyperfoil.tools.jjq.quarkus.test.ViewedGreeting;
import io.hyperfoil.tools.jjq.quarkus.test.ViewedGreeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * {@code quarkus.jjq.default-view-inclusion=false} excludes unannotated
 * properties whenever a view is active (issue #297).
 */
class JjqViewDefaultInclusionTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(ViewResource.class,
                    Views.class, Views.Public.class, Views.Internal.class,
                    ViewedGreeting.class, ViewedGreeting_JqMapping.class))
            .overrideConfigKey("quarkus.jjq.default-view-inclusion", "false");

    @Test
    void unannotatedPropertiesAreExcluded() {
        String json = given()
                .when().get("/views/public")
                .then().statusCode(200)
                .extract().asString();
        assertFalse(json.contains("plain"), json);
        assertFalse(json.contains("secret"), json);
    }
}
