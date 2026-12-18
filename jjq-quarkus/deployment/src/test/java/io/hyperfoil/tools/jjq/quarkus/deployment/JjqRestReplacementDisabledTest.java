package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Verifies explicit opt-out ({@code quarkus.jjq.rest-replacement=false}):
 * non-{@code @JqMapped} models remain declined by the REST providers and do
 * not get build-time direct readers (issues #266, #282).
 */
class JjqRestReplacementDisabledTest {

    public record UnmappedItem(@JsonProperty("item-id") String id, int count) {}

    @Path("/replacement-disabled")
    public static class DisabledResource {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public UnmappedItem echo(UnmappedItem item) {
            return item;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    UnmappedItem.class, DisabledResource.class))
            .overrideConfigKey("quarkus.jjq.rest-replacement", "false")
            .setLogRecordPredicate(r -> JjqProcessor.class.getName().equals(r.getLoggerName()))
            .assertLogRecords(records -> {
                List<String> formatted = records.stream()
                        .map(r -> r.getLevel() + ": " + formatLog(r))
                        .toList();
                assertTrue(records.stream().anyMatch(r -> r.getLevel().equals(Level.INFO)
                        && formatLog(r).contains(
                                "jjq: JSON endpoints: 0 served, 2 declined to container default, 0 unverifiable")),
                        () -> "Expected endpoint report INFO log, got: " + formatted);
                assertTrue(records.stream().anyMatch(r -> r.getLevel().equals(Level.WARNING)
                        && formatLog(r).contains("declined to container default (unmapped-pojo)")),
                        () -> "Expected WARN log for declined unmapped endpoint, got: " + formatted);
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
    void unmappedModelIsDeclinedWhenRestReplacementIsOptedOut() {
        assertNull(mapper.directReaderFor(UnmappedItem.class));
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"x\",\"count\":1}")
                .when().post("/replacement-disabled")
                .then()
                .statusCode(415);
    }
}
