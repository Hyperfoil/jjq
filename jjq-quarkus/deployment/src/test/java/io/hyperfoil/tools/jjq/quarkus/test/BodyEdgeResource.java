package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.Optional;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

/** Optional and primitive request-body edge cases (issue #296). */
@Path("/body-edge")
public class BodyEdgeResource {

    /**
     * Empty/{@code null} bodies must bind {@link Optional#empty()}.
     *
     * @param greeting the optional body
     * @return the message, or "empty"
     */
    @POST
    @Path("/optional")
    public String optional(Optional<Greeting> greeting) {
        return greeting.isPresent() ? greeting.get().message() : "empty";
    }

    /**
     * Primitive bodies reject empty and JSON-null payloads.
     *
     * @param value the primitive body
     * @return the same value
     */
    @POST
    @Path("/primitive")
    public int primitive(int value) {
        return value;
    }
}
