package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.builder.Version;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Verifies the auto-safe default of {@code quarkus.jjq.rest-replacement}
 * (issue #282): when a JSON-B REST engine coexists with {@code jjq-quarkus}
 * and the property is unset, jjq stays in strict {@code @JqMapped}-only mode
 * and leaves plain models to JSON-B.
 */
class JjqRestReplacementJsonbDefaultTest {

    public static class PlainJsonbPojo {
        @JsonbProperty("item-id")
        private String id;
        private int count;

        public PlainJsonbPojo() {}

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }
    }

    @Path("/jsonb-default")
    public static class PlainResource {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainJsonbPojo echo(PlainJsonbPojo item) {
            return item;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb", Version.getVersion()),
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb-deployment", Version.getVersion())))
            .withApplicationRoot(jar -> jar.addClasses(
                    PlainJsonbPojo.class, PlainResource.class))
            .setLogRecordPredicate(r -> JjqProcessor.class.getName().equals(r.getLoggerName()))
            .assertLogRecords(records -> {
                List<String> formatted = records.stream()
                        .map(r -> r.getLevel() + ": " + formatLog(r))
                        .toList();
                assertTrue(records.stream().anyMatch(r -> r.getLevel().equals(Level.INFO)
                        && formatLog(r).contains(
                                "jjq: JSON endpoints: 0 served by JqMapper, 2 delegated to JSON-B, 0 unverifiable")),
                        () -> "Expected JSON-B delegation endpoint report INFO log, got: " + formatted);
                assertTrue(records.stream().noneMatch(r -> r.getLevel().equals(Level.WARNING)),
                        () -> "Expected no WARN logs when JSON-B serves delegated endpoints, got: " + formatted);
                assertTrue(records.stream().noneMatch(r -> r.getLevel().intValue() >= Level.INFO.intValue()
                        && formatLog(r).contains("quarkus.jjq.rest-replacement defaults to false")),
                        () -> "Expected rest-replacement default notice to stay at DEBUG, got: " + formatted);
            });

    private static String formatLog(LogRecord record) {
        if (record.getMessage() == null) {
            return "";
        }
        Object[] params = record.getParameters();
        return params != null && params.length > 0
                ? String.format(record.getMessage(), params)
                : record.getMessage();
    }

    @Inject
    JqMapper mapper;

    @Test
    void jsonbCoexistenceKeepsReplacementOffWhenUnset() {
        assertNull(mapper.directReaderFor(PlainJsonbPojo.class),
                "auto-safe default must not generate replacement-mode readers when JSON-B is present");

        given()
                .contentType("application/json")
                .body("{\"item-id\":\"x\",\"count\":1}")
                .when().post("/jsonb-default")
                .then()
                .statusCode(200)
                .body("item-id", equalTo("x"))
                .body("count", equalTo(1));
    }
}
