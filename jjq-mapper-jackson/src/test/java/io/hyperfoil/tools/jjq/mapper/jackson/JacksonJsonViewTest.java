package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.annotation.JsonView;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import org.junit.jupiter.api.Test;

/**
 * Jackson {@code @JsonView} bridging (issue #297): record components,
 * accessors, hierarchy matching, default-view inclusion and the view-scoped
 * mapper entry points.
 */
class JacksonJsonViewTest {

    public interface Public {
    }

    public interface Internal extends Public {
    }

    @JqMapped
    record User(@JsonView(Public.class) String name,
                @JsonView(Internal.class) String email,
                String plain) {
    }

    public static class Pojo {
        @JsonView(Public.class)
        public String name;

        @JsonView(Internal.class)
        private String email;

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }
    }

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    @Test
    void publicViewHidesInternalProperties() {
        assertEquals("{\"name\":\"ann\",\"plain\":\"p\"}",
                mapper.toJsonWithView(new User("ann", "ann@example.com", "p"),
                        Public.class));
    }

    @Test
    void subtypeViewIncludesParentViews() {
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}",
                mapper.toJsonWithView(new User("ann", "ann@example.com", "p"),
                        Internal.class));
    }

    @Test
    void accessorViewsAreHonored() {
        Pojo pojo = new Pojo();
        pojo.name = "ann";
        pojo.email = "ann@example.com";
        assertEquals("{\"name\":\"ann\"}", mapper.toJsonWithView(pojo, Public.class));
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\"}",
                mapper.toJsonWithView(pojo, Internal.class));
    }

    @Test
    void deserializationSkipsInvisibleProperties() {
        String json = "{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}";
        User publicUser = mapper.fromJsonWithView(json, User.class, Public.class);
        assertEquals("ann", publicUser.name());
        assertNull(publicUser.email());
        assertEquals("p", publicUser.plain());

        Pojo pojo = mapper.fromJsonWithView(json, Pojo.class, Public.class);
        assertEquals("ann", pojo.name);
        assertNull(pojo.email);
    }

    @Test
    void defaultViewInclusionCanBeDisabled() {
        JqMapper strict = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .defaultViewInclusion(false)
                .build();
        assertEquals("{\"name\":\"ann\"}",
                strict.toJsonWithView(new User("ann", "ann@example.com", "p"),
                        Public.class));
    }
}
