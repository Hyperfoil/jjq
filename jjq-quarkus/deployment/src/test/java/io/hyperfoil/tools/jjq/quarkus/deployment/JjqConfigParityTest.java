package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.DatePojo;
import io.hyperfoil.tools.jjq.quarkus.test.JqValueResource;
import io.hyperfoil.tools.jjq.quarkus.test.NamingPojo;
import io.hyperfoil.tools.jjq.quarkus.test.OffsetPojo;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Serialization-side {@code quarkus.jjq.*} parity with the mapper builder
 * options landed in #294 (issue #295).
 */
class JjqConfigParityTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    NamingPojo.class, DatePojo.class, OffsetPojo.class,
                    JqValueResource.class))
            .overrideConfigKey("quarkus.jjq.property-naming-strategy", "snake_case")
            .overrideConfigKey("quarkus.jjq.serialization-inclusion", "non-null")
            .overrideConfigKey("quarkus.jjq.write-dates-as-timestamps", "true")
            .overrideConfigKey("quarkus.jjq.pretty-print", "true")
            .overrideConfigKey("quarkus.jjq.timezone", "Europe/Oslo");

    @Inject
    JqMapper mapper;

    @Test
    void namingAndInclusionDefaults() {
        String json = mapper.toJson(new NamingPojo("ann", "lee", null));
        assertTrue(json.contains("\"first_name\""), json);
        assertTrue(json.contains("\"last_name\""), json);
        assertFalse(json.contains("nickname"), json);
        assertTrue(json.contains("\n"), "pretty-print should indent the document");
    }

    @Test
    void timestampsDefault() {
        String json = mapper.toJson(new DatePojo(LocalDate.of(2026, 12, 12)));
        assertTrue(json.replace(" ", "").contains("[2026,12,12]"), json);
    }

    @Test
    void rawJqValueResponsesArePrettyPrinted() {
        given()
                .contentType("application/json")
                .body("{\"a\":1}")
                .when().post("/jvalue")
                .then()
                .statusCode(200)
                .body(containsString("\n"));
    }

    @Test
    void timezoneDefault() {
        OffsetPojo parsed = mapper.fromJson("{\"at\":0}", OffsetPojo.class);
        assertEquals(ZoneOffset.ofHours(1), parsed.at().getOffset());
        assertEquals(1, parsed.at().getHour());
    }
}
