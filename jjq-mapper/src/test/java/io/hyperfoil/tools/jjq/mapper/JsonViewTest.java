package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/**
 * Native {@code @JqView} filtering (issue #297): hierarchy matching,
 * default-view inclusion, nested values, creator parameters and the
 * view-scoped entry points.
 */
class JsonViewTest {

    public interface Public {
    }

    public interface Internal extends Public {
    }

    @JqMapped
    public record User(@JqView(Public.class) String name,
                       @JqView(Internal.class) String email,
                       String plain) {
    }

    @JqMapped
    public record Wrapper(User user) {
    }

    @JqMapped
    record PackageUser(@JqView(Public.class) String name,
                       @JqView(Internal.class) String secret) {
    }

    @JqMapped
    public record PrimitiveSecret(@JqView(Internal.class) int secret, String name) {
    }

    public static class CreatorPojo {
        public final String name;
        public final String email;

        @JqCreator
        public CreatorPojo(@JqName("name") @JqView(Public.class) String name,
                           @JqName("email") @JqView(Internal.class) String email) {
            this.name = name;
            this.email = email;
        }
    }

    private final JqMapper mapper = JqMapper.builder().build();

    @Test
    void noViewKeepsEveryProperty() {
        User user = new User("ann", "ann@example.com", "p");
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}",
                mapper.toJson(user));
    }

    @Test
    void publicViewHidesInternalProperties() {
        User user = new User("ann", "ann@example.com", "p");
        assertEquals("{\"name\":\"ann\",\"plain\":\"p\"}",
                mapper.toJsonWithView(user, Public.class));
    }

    @Test
    void subtypeViewIncludesParentViews() {
        User user = new User("ann", "ann@example.com", "p");
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}",
                mapper.toJsonWithView(user, Internal.class));
    }

    @Test
    void defaultViewInclusionCanBeDisabled() {
        User user = new User("ann", "ann@example.com", "p");
        JqMapper strict = JqMapper.builder().defaultViewInclusion(false).build();
        assertEquals("{\"name\":\"ann\"}", strict.toJsonWithView(user, Public.class));
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\"}",
                strict.toJsonWithView(user, Internal.class));
    }

    @Test
    void byteAndTreeEntryPointsMatch() {
        User user = new User("ann", "ann@example.com", "p");
        assertEquals("{\"name\":\"ann\",\"plain\":\"p\"}",
                new String(mapper.toJsonBytesWithView(user, Public.class),
                        java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("{\"name\":\"ann\",\"plain\":\"p\"}",
                mapper.toJqValueWithView(user, Public.class).toJsonString());
    }

    @Test
    void wrapperAppliesTheViewToNestedValues() {
        Wrapper wrapper = new Wrapper(new User("ann", "ann@example.com", "p"));
        assertEquals("{\"user\":{\"name\":\"ann\",\"plain\":\"p\"}}",
                mapper.toJsonWithView(wrapper, Public.class));
    }

    @Test
    void deserializationSkipsInvisibleProperties() {
        String json = "{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}";
        User publicUser = mapper.fromJsonWithView(json, User.class, Public.class);
        assertEquals("ann", publicUser.name());
        assertNull(publicUser.email());
        assertEquals("p", publicUser.plain());

        User internalUser = mapper.fromJsonWithView(json, User.class, Internal.class);
        assertEquals("ann@example.com", internalUser.email());
    }

    @Test
    void excludedPrimitiveCreatorParameterUsesDefault() {
        PrimitiveSecret value = mapper.fromJsonWithView(
                "{\"secret\":7,\"name\":\"ann\"}", PrimitiveSecret.class, Public.class);
        assertEquals(0, value.secret());
        assertEquals("ann", value.name());
    }

    @Test
    void creatorParameterViewsAreHonored() {
        String json = "{\"name\":\"ann\",\"email\":\"ann@example.com\"}";
        CreatorPojo publicUser = mapper.fromJsonWithView(json, CreatorPojo.class, Public.class);
        assertEquals("ann", publicUser.name);
        assertNull(publicUser.email);
        CreatorPojo internalUser = mapper.fromJsonWithView(json, CreatorPojo.class, Internal.class);
        assertEquals("ann@example.com", internalUser.email);
    }

    @Test
    void packagePrivateRecordAndCreateMapper() throws Exception {
        assertNotNull(PackageUser.class.getRecordComponents()[0]
                .getAnnotation(JqView.class));
        assertEquals("{\"name\":\"ann\"}",
                JqMapper.builder().build().toJsonWithView(
                        new PackageUser("ann", "s"), Public.class));
    }

    @Test
    void viewMapperNeverUsesGeneratedMappings() {
        GeneratedMapping<User> sentinel = new GeneratedMapping<>() {
            @Override
            public User fromJqValue(io.hyperfoil.tools.jjq.value.JqValue input, JqMapper m) {
                throw new AssertionError("view mapping must bypass GeneratedMapping");
            }

            @Override
            public io.hyperfoil.tools.jjq.value.JqValue toJqValue(User instance, JqMapper m) {
                throw new AssertionError("view mapping must bypass GeneratedMapping");
            }

            @Override
            public Class<User> type() {
                return User.class;
            }
        };
        JqMapper registering = JqMapper.builder().register(sentinel).build();
        assertEquals("{\"name\":\"ann\",\"plain\":\"p\"}",
                registering.toJsonWithView(new User("ann", "a@b", "p"), Public.class));
    }
}
