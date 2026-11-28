package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.List;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/** REST fixture with a top-level List&lt;DirectPojo&gt; request body (issue #7). */
@Path("/direct-pojo-list")
public class DirectPojoListResource {

    @POST
    @Path("/echo")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public List<DirectPojo> echo(List<DirectPojo> in) {
        return in;
    }
}
