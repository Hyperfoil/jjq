package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/** REST fixture with a top-level DirectPojo[] request body (issue #7). */
@Path("/direct-pojo-array")
public class DirectPojoArrayResource {

    @POST
    @Path("/echo")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public DirectPojo[] echo(DirectPojo[] in) {
        return in;
    }
}
