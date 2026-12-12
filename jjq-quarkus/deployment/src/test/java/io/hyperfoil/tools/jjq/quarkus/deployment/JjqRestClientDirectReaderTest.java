package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * With rest-replacement off, {@code @RegisterRestClient} response payloads
 * still get build-time direct readers (issue #296).
 */
class JjqRestClientDirectReaderTest {

    /** Client-only response type: no server endpoint declares it. */
    @Path("/client-only")
    @RegisterRestClient
    public interface ClientOnlyApi {
        @GET
        Greeting greeting();
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class, ClientOnlyApi.class))
            .overrideConfigKey("quarkus.jjq.rest-replacement", "false");

    @Inject
    JqMapper mapper;

    @Test
    void clientResponseTypeHasAReader() {
        assertNotNull(mapper.directReaderFor(Greeting.class));
    }
}
