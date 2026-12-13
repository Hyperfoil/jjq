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

    @JqMapped
    record EmptyView(String name, @JqView({}) String hidden) {
    }

    public interface Animal {
    }

    @JqMapped
    record Dog(String name, @JqView(Internal.class) String secret) implements Animal {
    }

    public static class MutableUser {
        @JqView(Public.class)
        public String name;
        @JqView(Internal.class)
        public String email;
    }

    public static class RequiredCreator {
        public final String name;
        public final String secret;

        @JqCreator
        public RequiredCreator(
                @JqName("name") @JqView(Public.class) String name,
                @JqName("secret") @JqRequired @JqView(Internal.class) String secret) {
            this.name = name;
            this.secret = secret;
        }
    }

    public static class FieldViewCreator {
        @JqView(Public.class)
        public final String name;
        @JqView(Internal.class)
        public final String secret;

        @JqCreator
        public FieldViewCreator(@JqName("name") String name,
                                @JqName("secret") String secret) {
            this.name = name;
            this.secret = secret;
        }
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
    void withViewCanSwitchViews() {
        User user = new User("ann", "ann@example.com", "p");
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}",
                mapper.withView(Public.class).withView(Internal.class).toJson(user));
        assertEquals("{\"name\":\"ann\",\"email\":\"ann@example.com\",\"plain\":\"p\"}",
                mapper.withView(Public.class).toJsonWithView(user, Internal.class));
    }

    @Test
    void registeredPolymorphicFamiliesSurviveViewBinding() {
        PolyConfig config = new PolyConfig("kind", java.util.Map.of("dog", Dog.class));
        JqMapper poly = JqMapper.builder().registerPoly(Animal.class, config).build();
        Dog dog = (Dog) poly.fromJsonWithView(
                "{\"kind\":\"dog\",\"name\":\"rex\",\"secret\":\"s\"}",
                Animal.class, Public.class);
        assertEquals("rex", dog.name());
        assertNull(dog.secret());
    }

    @Test
    void emptyViewArrayExcludesUnderEveryView() {
        EmptyView value = new EmptyView("ann", "hidden");
        assertEquals("{\"name\":\"ann\",\"hidden\":\"hidden\"}",
                mapper.toJson(value));
        assertEquals("{\"name\":\"ann\"}",
                mapper.toJsonWithView(value, Public.class));
    }

    @Test
    void updateValueHonorsTheActiveView() {
        MutableUser user = new MutableUser();
        user.name = "old";
        user.email = "secret";
        mapper.withView(Public.class).updateValue(user,
                "{\"name\":\"new\",\"email\":\"changed\"}");
        assertEquals("new", user.name);
        assertEquals("secret", user.email);
    }

    @Test
    void excludedRequiredCreatorParameterDoesNotFail() {
        RequiredCreator value = mapper.fromJsonWithView(
                "{\"name\":\"ann\"}", RequiredCreator.class, Public.class);
        assertEquals("ann", value.name);
        assertNull(value.secret);
    }

    @Test
    void creatorParametersInheritFieldViews() {
        FieldViewCreator value = mapper.fromJsonWithView(
                "{\"name\":\"ann\",\"secret\":\"s\"}",
                FieldViewCreator.class, Public.class);
        assertEquals("ann", value.name);
        assertNull(value.secret);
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
