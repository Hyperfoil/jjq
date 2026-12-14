package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.smallrye.mutiny.Multi;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/** Server streaming fixtures for NDJSON / stream+json (issue #296). */
@Path("/ndjson")
public class NdjsonResource {

    /**
     * Newline-delimited JSON stream.
     *
     * @return two greetings, one per line
     */
    @GET
    @Produces("application/x-ndjson")
    public Multi<Greeting> ndjson() {
        return Multi.createFrom().items(new Greeting("a", 1), new Greeting("b", 2));
    }

    /**
     * Jackson's stream+json media type.
     *
     * @return two greetings, one per line
     */
    @GET
    @Path("/stream")
    @Produces("application/stream+json")
    public Multi<Greeting> streamJson() {
        return Multi.createFrom().items(new Greeting("c", 3), new Greeting("d", 4));
    }

    /**
     * Server-sent events carrying JSON objects.
     *
     * @return two events
     */
    @GET
    @Path("/sse")
    @Produces(MediaType.SERVER_SENT_EVENTS)
    public Multi<Greeting> sse() {
        return Multi.createFrom().items(new Greeting("e", 5), new Greeting("f", 6));
    }

    /**
     * Raw JqValue line-delimited stream.
     *
     * @return two JSON values
     */
    @GET
    @Path("/jvalues")
    @Produces("application/x-ndjson")
    public Multi<JqValue> jvalues() {
        return Multi.createFrom().items(
                JqValues.parse("{\"a\":1}"), JqValues.parse("{\"b\":2}"));
    }
}
