package io.hyperfoil.tools.jjq.quarkus.test;

import com.fasterxml.jackson.annotation.JsonView;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/** Endpoint-level view dispatch fixture (issue #297). */
@Path("/views")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class ViewResource {

    /**
     * Public projection response.
     *
     * @return the fixture
     */
    @GET
    @Path("/public")
    @JsonView(Views.Public.class)
    public ViewedGreeting publicView() {
        return new ViewedGreeting("ann", "secret", "plain");
    }

    /**
     * Internal projection response.
     *
     * @return the fixture
     */
    @GET
    @Path("/internal")
    @JsonView(Views.Internal.class)
    public ViewedGreeting internalView() {
        return new ViewedGreeting("ann", "secret", "plain");
    }

    /**
     * Public projection request and response.
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    @Path("/public")
    @JsonView(Views.Public.class)
    public ViewedGreeting publicEcho(ViewedGreeting greeting) {
        return greeting;
    }

    /**
     * Internal projection request and response.
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    @Path("/internal")
    @JsonView(Views.Internal.class)
    public ViewedGreeting internalEcho(ViewedGreeting greeting) {
        return greeting;
    }

    /**
     * Parameter-level view: the method has no view, only the body parameter.
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    @Path("/parameter")
    public ViewedGreeting parameterView(
            @JsonView(Views.Public.class) ViewedGreeting greeting) {
        return greeting;
    }

    /**
     * Asymmetric views: wider response view on the method, narrower input
     * view on the body parameter (input must win).
     *
     * @param greeting the body
     * @return the same body
     */
    @POST
    @Path("/asymmetric")
    @JsonView(Views.Internal.class)
    public ViewedGreeting asymmetric(
            @JsonView(Views.Public.class) ViewedGreeting greeting) {
        return greeting;
    }
}
