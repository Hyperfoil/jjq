package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.BitSet;
import java.util.Map;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/** OpenAPI schema fixture endpoints (#299). */
@Path("/openapi-fixture")
public class OpenApiResource {

    @GET
    @Path("/doc")
    @Produces(MediaType.APPLICATION_JSON)
    public ApiDoc doc() {
        return new ApiDoc("x", "hidden", 1, "plain");
    }

    @GET
    @Path("/shape")
    @Produces(MediaType.APPLICATION_JSON)
    public Shape shape() {
        return new Circle(1, Map.of(), new Point(0, 0), new BitSet());
    }

    @GET
    @Path("/legacy")
    @Produces(MediaType.APPLICATION_JSON)
    public LegacyDoc legacy() {
        return new LegacyDoc();
    }
}
