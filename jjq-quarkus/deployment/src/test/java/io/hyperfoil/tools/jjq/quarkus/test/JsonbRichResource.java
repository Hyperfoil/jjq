package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path("/jsonb-rich")
public class JsonbRichResource {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public JsonbRich echo(JsonbRich body) {
        return body;
    }

    @POST
    @Path("/boxed")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public JsonbBoxed boxed(JsonbBoxed body) {
        return body;
    }

    @POST
    @Path("/visible")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public JsonbVisibilityPojo visible(JsonbVisibilityPojo body) {
        return body;
    }
}
