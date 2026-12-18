package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbClientMessageBodyReader;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbClientMessageBodyWriter;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbGeneratedRegistry;
import io.quarkus.builder.Version;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.QuarkusExtensionTest;
import io.restassured.RestAssured;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * End-to-end Quarkus REST Client + {@code quarkus-rest-client-jsonb} fast-path
 * verification: client JSON-B providers registered, build-time JSON-B bytecode
 * generation covers client DTOs, POJO and {@code List<T>} round-trips succeed,
 * and malformed JSON surfaces as {@link ProcessingException}.
 */
class JjqJsonbRestClientFastPathTest {

    public static class ClientHeroDto {
        private Long id;
        private String name;

        public ClientHeroDto() {}

        public ClientHeroDto(Long id, String name) {
            this.id = id;
            this.name = name;
        }

        @JsonbProperty("id")
        public Long getId() { return id; }
        @JsonbProperty("id")
        public void setId(Long id) { this.id = id; }

        @JsonbProperty("hero_name")
        public String getName() { return name; }
        @JsonbProperty("hero_name")
        public void setName(String name) { this.name = name; }
    }

    @Path("/jsonb-client-fast")
    public static class ServerResource {

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public String echo(String raw) {
            return raw;
        }

        @POST
        @Path("/raw")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        public String raw(String raw) {
            return raw;
        }

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        public Response malformed() {
            return Response.ok("{bad", MediaType.APPLICATION_JSON).build();
        }
    }

    @Path("/jsonb-client-fast")
    @RegisterRestClient
    public interface HeroClientApi {

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        ClientHeroDto echo(ClientHeroDto hero);

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        List<ClientHeroDto> echoList(List<ClientHeroDto> heroes);

        @POST
        @Path("/raw")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        String sendRaw(ClientHeroDto hero);

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        ClientHeroDto malformed();
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    Dependency.of("io.quarkus", "quarkus-rest-client-jsonb", Version.getVersion()),
                    Dependency.of("io.quarkus", "quarkus-rest-client-jsonb-deployment", Version.getVersion())))
            .withApplicationRoot(jar -> jar.addClasses(
                    ClientHeroDto.class, ServerResource.class, HeroClientApi.class));

    @Inject
    Instance<JjqJsonbClientMessageBodyReader> clientReader;

    @Inject
    Instance<JjqJsonbClientMessageBodyWriter> clientWriter;

    @Inject
    Instance<JjqJsonbGeneratedRegistry> registries;

    private HeroClientApi client() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(HeroClientApi.class);
    }

    @Test
    void clientProvidersAndGeneratedFastPathsAreRegistered() {
        assertTrue(clientReader.isResolvable(), "JjqJsonbClientMessageBodyReader must be registered");
        assertTrue(clientWriter.isResolvable(), "JjqJsonbClientMessageBodyWriter must be registered");
        assertTrue(registries.isResolvable(), "JjqJsonbGeneratedRegistry must be generated for REST client DTOs");
        JjqJsonbGeneratedRegistry reg = registries.get();
        assertTrue(reg.mappings().stream().anyMatch(m -> m.type() == ClientHeroDto.class),
                "ClientHeroDto mapping must be generated");
        assertTrue(reg.directReaders().stream().anyMatch(r -> r.type() == ClientHeroDto.class),
                "ClientHeroDto direct reader must be generated");
        assertTrue(reg.directListReaders().containsKey(ClientHeroDto.class),
                "List<ClientHeroDto> direct list reader must be generated");
    }

    @Test
    void clientRoundTripsPojoAndListAndRejectsMalformedJson() {
        HeroClientApi api = client();
        String wire = api.sendRaw(new ClientHeroDto(7L, "Ada"));
        // JSON-B orders properties lexicographically by default and applies @JsonbProperty("hero_name").
        assertEquals("{\"hero_name\":\"Ada\",\"id\":7}", wire);

        ClientHeroDto echoed = api.echo(new ClientHeroDto(7L, "Ada"));
        assertEquals(7L, echoed.getId());
        assertEquals("Ada", echoed.getName());

        List<ClientHeroDto> list = api.echoList(List.of(
                new ClientHeroDto(1L, "Ada"),
                new ClientHeroDto(2L, "Grace")));
        assertEquals(2, list.size());
        assertEquals("Grace", list.get(1).getName());

        // MicroProfile REST Client unwraps ProcessingException when its cause is a RuntimeException (JsonbException).
        assertThrows(JsonbException.class, api::malformed);

        // Jakarta Client / Response.readEntity preserves ProcessingException wrapping JsonbException.
        try (var jaxrsClient = ClientBuilder.newClient()) {
            Response resp = jaxrsClient
                    .target("http://localhost:" + RestAssured.port + "/jsonb-client-fast/malformed")
                    .request(MediaType.APPLICATION_JSON)
                    .get();
            ProcessingException pe = assertThrows(ProcessingException.class,
                    () -> resp.readEntity(ClientHeroDto.class));
            assertTrue(pe.getCause() instanceof JsonbException,
                    "expected JsonbException cause, got: " + pe);
        }
    }
}
