package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import java.security.Principal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqBuilder;
import io.hyperfoil.tools.jjq.mapper.JqId;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqView;
import io.hyperfoil.tools.jjq.quarkus.DisableSecureSerialization;
import io.hyperfoil.tools.jjq.quarkus.EnableSecureSerialization;
import io.hyperfoil.tools.jjq.quarkus.SecureField;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.annotation.Priority;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;

/** Role-guarded response properties (issue #296). */
class JjqSecureFieldTest {

    @JqMapped
    public record SecretBody(String name,
            @SecureField(rolesAllowed = "admin") String secret,
            @SecureField(rolesAllowed = {"admin", "auditor"}) String audit) {
    }

    private static SecretBody body() {
        return new SecretBody("public", "secret", "audit");
    }

    /** Getter-carried guard (the annotation target includes methods). */
    @JqMapped
    public record Wrapper(SecretBody inner, String label) {
    }

    public interface PublicView {
    }

    @JqMapped
    public record ViewedBody(@JqView(PublicView.class) String name,
            @JqView(PublicView.class) @SecureField(rolesAllowed = "admin") String secret) {
    }

    @JqMapped
    public record EmptyRolesBody(String name,
            @SecureField(rolesAllowed = {}) String never) {
    }

    @JqMapped
    public record ResolverBody(@SecureField(rolesAllowed = "admin") String secret,
            String name) {
    }

    @JqMapped
    @JqId
    public record IdSecret(String id,
            @SecureField(rolesAllowed = "admin") String secret) {
    }

    @JqMapped
    @JqBuilder(value = BuiltBody.Builder.class, factory = "builder", prefix = "")
    public static class BuiltBody {
        @JqView(PublicView.class)
        private String name;
        @JqView(PublicView.class)
        @SecureField(rolesAllowed = "admin")
        private String secret;

        public static Builder builder() {
            return new Builder();
        }

        public String getName() {
            return name;
        }

        public String getSecret() {
            return secret;
        }

        public static class Builder {
            private String name;
            private String secret;

            public Builder name(String name) {
                this.name = name;
                return this;
            }

            public Builder secret(String secret) {
                this.secret = secret;
                return this;
            }

            public BuiltBody build() {
                BuiltBody body = new BuiltBody();
                body.name = name;
                body.secret = secret;
                return body;
            }
        }
    }

    @JqMapped
    public static class GetterBody {
        private String name;
        private String secret;

        public GetterBody() {
        }

        public GetterBody(String name, String secret) {
            this.name = name;
            this.secret = secret;
        }

        public String getName() {
            return name;
        }

        @SecureField(rolesAllowed = "admin")
        public String getSecret() {
            return secret;
        }
    }

    @Path("/secure")
    public static class SecureResource {
        @GET
        @Produces(MediaType.APPLICATION_JSON)
        public SecretBody show() {
            return body();
        }

        @GET
        @Path("/disabled")
        @Produces(MediaType.APPLICATION_JSON)
        @DisableSecureSerialization
        public SecretBody disabled() {
            return body();
        }

        @GET
        @Path("/getter")
        @Produces(MediaType.APPLICATION_JSON)
        public GetterBody getter() {
            return new GetterBody("public", "secret");
        }

        @GET
        @Path("/nested")
        @Produces(MediaType.APPLICATION_JSON)
        public Wrapper nested() {
            return new Wrapper(body(), "outer");
        }

        @GET
        @Path("/viewed")
        @Produces(MediaType.APPLICATION_JSON)
        @JqView(PublicView.class)
        public ViewedBody viewed() {
            return new ViewedBody("public", "secret");
        }

        @GET
        @Path("/empty-roles")
        @Produces(MediaType.APPLICATION_JSON)
        public EmptyRolesBody emptyRoles() {
            return new EmptyRolesBody("public", "never");
        }

        @GET
        @Path("/resolver")
        @Produces(MediaType.APPLICATION_JSON)
        public ResolverBody resolver() {
            return new ResolverBody("secret", "public");
        }

        @GET
        @Path("/built")
        @Produces(MediaType.APPLICATION_JSON)
        @JqView(PublicView.class)
        public BuiltBody built() {
            return BuiltBody.builder().name("public").secret("secret").build();
        }

        @GET
        @Path("/id")
        @Produces(MediaType.APPLICATION_JSON)
        public IdSecret id() {
            return new IdSecret("id-1", "secret");
        }
    }

    @Path("/secure-disabled")
    @DisableSecureSerialization
    public static class DisabledResource {
        @GET
        @Produces(MediaType.APPLICATION_JSON)
        public SecretBody show() {
            return body();
        }

        @GET
        @Path("/enabled")
        @Produces(MediaType.APPLICATION_JSON)
        @EnableSecureSerialization
        public SecretBody enabled() {
            return body();
        }
    }

    /** Context resolver that returns a mapper built without the jjq bridge. */
    @Provider
    public static class PlainResolver implements ContextResolver<JqMapper> {
        private final JqMapper plain = JqMapper.builder().build();

        @Override
        public JqMapper getContext(Class<?> type) {
            return type == ResolverBody.class ? plain : null;
        }
    }

    /** Header-driven security context: {@code X-Test-Roles: admin,auditor}. */
    @Provider
    @Priority(Priorities.AUTHENTICATION)
    public static class TestRoleFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            String header = request.getHeaderString("X-Test-Roles");
            String[] roles = header == null || header.isBlank()
                    ? new String[0] : header.split(",");
            request.setSecurityContext(new SecurityContext() {
                @Override
                public Principal getUserPrincipal() {
                    return () -> "tester";
                }

                @Override
                public boolean isUserInRole(String role) {
                    for (String granted : roles) {
                        if (granted.trim().equals(role)) return true;
                    }
                    return false;
                }

                @Override
                public boolean isSecure() {
                    return false;
                }

                @Override
                public String getAuthenticationScheme() {
                    return "test";
                }
            });
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    SecretBody.class, Wrapper.class, GetterBody.class, ViewedBody.class,
                    EmptyRolesBody.class, ResolverBody.class, BuiltBody.class, IdSecret.class,
                    PublicView.class,
                    SecureResource.class, DisabledResource.class, PlainResolver.class,
                    TestRoleFilter.class));

    @Test
    void adminSeesGuardedFields() {
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", is("secret"))
                .body("audit", is("audit"));
    }

    @Test
    void unprivilegedCallerDoesNotSeeGuardedFields() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue())
                .body("audit", nullValue());
    }

    @Test
    void anyMatchingRoleIncludesTheField() {
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "auditor")
                .when().get("/secure")
                .then().statusCode(200)
                .body("secret", nullValue())
                .body("audit", is("audit"));
    }

    @Test
    void methodDisableTurnsFilteringOff() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/disabled")
                .then().statusCode(200)
                .body("secret", is("secret"))
                .body("audit", is("audit"));
    }

    @Test
    void classDisableTurnsFilteringOff() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure-disabled")
                .then().statusCode(200)
                .body("secret", is("secret"))
                .body("audit", is("audit"));
    }

    @Test
    void methodEnableOverridesClassDisable() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure-disabled/enabled")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue())
                .body("audit", nullValue());
    }

    @Test
    void getterAnnotationIsHonoredWithoutRoles() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/getter")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue());
    }

    @Test
    void getterAnnotationIsHonoredForAdmin() {
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/getter")
                .then().statusCode(200)
                .body("secret", is("secret"));
    }

    @Test
    void nestedGeneratedBeanStillFilters() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/nested")
                .then().statusCode(200)
                .body("label", is("outer"))
                .body("inner.name", is("public"))
                .body("inner.secret", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/nested")
                .then().statusCode(200)
                .body("inner.secret", is("secret"));
    }

    @Test
    void viewAndSecureFieldCompose() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/viewed")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/viewed")
                .then().statusCode(200)
                .body("secret", is("secret"));
    }

    @Test
    void builderViewAndSecureFieldCompileAndCompose() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/built")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/built")
                .then().statusCode(200)
                .body("secret", is("secret"));
    }

    @Test
    void identityWrappedGeneratedMappingFiltersSecureFields() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/id")
                .then().statusCode(200)
                .body("id", is("id-1"))
                .body("secret", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/id")
                .then().statusCode(200)
                .body("secret", is("secret"));
    }

    @Test
    void emptyRolesFailClosed() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/empty-roles")
                .then().statusCode(200)
                .body("never", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/empty-roles")
                .then().statusCode(200)
                .body("never", nullValue());
    }

    @Test
    void contextResolverMapperStillAppliesSecureFields() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/secure/resolver")
                .then().statusCode(200)
                .body("name", is("public"))
                .body("secret", nullValue());
        given().accept(MediaType.APPLICATION_JSON)
                .header("X-Test-Roles", "admin")
                .when().get("/secure/resolver")
                .then().statusCode(200)
                .body("secret", is("secret"));
    }
}
