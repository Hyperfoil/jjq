package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

/** ISO-8859-1 request/response fixture (issue #296). */
@Path("/charset")
public class CharsetResource {

    /**
     * Echo a body declared as ISO-8859-1 in both directions.
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    @Path("/latin")
    @Consumes("application/json;charset=ISO-8859-1")
    @Produces("application/json;charset=ISO-8859-1")
    public Greeting latin(Greeting greeting) {
        return greeting;
    }
}
