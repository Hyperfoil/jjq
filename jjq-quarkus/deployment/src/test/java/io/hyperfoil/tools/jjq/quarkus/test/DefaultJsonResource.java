package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

/** Endpoints without {@code @Produces}/{@code @Consumes} (issue #296). */
@Path("/default-json")
public class DefaultJsonResource {

    /**
     * Response with no media type annotation.
     *
     * @return a mapped record
     */
    @GET
    public Greeting get() {
        return new Greeting("hi", 1);
    }

    /**
     * Request/response without media type annotations.
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    public Greeting echo(Greeting greeting) {
        return greeting;
    }

    /**
     * Response used with an explicit {@code Accept: text/json}.
     *
     * @return a mapped record
     */
    @GET
    @Path("/text")
    @Produces("text/json")
    public Greeting text() {
        return new Greeting("text", 2);
    }
}
