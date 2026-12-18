package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * Verifies the 7 build-time {@code quarkus.jjq.*} options exposed for 0.3.1:
 * {@code accept-case-insensitive-properties}, {@code read-unknown-enum-values-as-null},
 * {@code accept-single-value-as-array}, {@code order-map-entries-by-keys},
 * {@code sort-properties-alphabetically}, {@code wrap-root-value}, and
 * {@code unwrap-root-value}.
 */
class JjqConfigParityPreReleaseTest {

    public enum Status { OPEN, CLOSED }

    public record Envelope(String zebra, String alpha, Status status, List<String> tags) {}

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(Status.class, Envelope.class))
            .overrideConfigKey("quarkus.jjq.accept-case-insensitive-properties", "true")
            .overrideConfigKey("quarkus.jjq.read-unknown-enum-values-as-null", "true")
            .overrideConfigKey("quarkus.jjq.accept-single-value-as-array", "true")
            .overrideConfigKey("quarkus.jjq.order-map-entries-by-keys", "true")
            .overrideConfigKey("quarkus.jjq.sort-properties-alphabetically", "true")
            .overrideConfigKey("quarkus.jjq.wrap-root-value", "true")
            .overrideConfigKey("quarkus.jjq.unwrap-root-value", "true");

    @Inject
    JqMapper mapper;

    @Test
    void rootWrappingSortingCaseInsensitiveSingleArrayAndUnknownEnumNull() {
        Envelope src = new Envelope("z", "a", Status.OPEN, List.of("t1"));
        String json = mapper.toJson(src);
        // wrap-root-value + sort-properties-alphabetically
        assertEquals("{\"Envelope\":{\"alpha\":\"a\",\"status\":\"OPEN\",\"tags\":[\"t1\"],\"zebra\":\"z\"}}",
                json);

        // unwrap-root-value + accept-case-insensitive-properties +
        // read-unknown-enum-values-as-null + accept-single-value-as-array
        String input = "{\"Envelope\":{\"ZEBRA\":\"z2\",\"AlPhA\":\"a2\",\"status\":\"NO_SUCH\",\"tags\":\"solo\"}}";
        Envelope decoded = mapper.fromJson(input, Envelope.class);
        assertEquals("z2", decoded.zebra());
        assertEquals("a2", decoded.alpha());
        assertNull(decoded.status());
        assertEquals(List.of("solo"), decoded.tags());
    }

    @Test
    void orderMapEntriesByKeys() {
        Map<String, Integer> unsorted = new LinkedHashMap<>();
        unsorted.put("c", 3);
        unsorted.put("a", 1);
        unsorted.put("b", 2);
        String json = mapper.toJson(unsorted);
        assertEquals("{\"LinkedHashMap\":{\"a\":1,\"b\":2,\"c\":3}}", json);
    }
}
