package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Full @JsonAutoDetect visibility and bare @JsonProperty (issue #290):
 * private fields without accessors opt into detection via
 * fieldVisibility=ANY/NON_PRIVATE or a bare @JsonProperty annotation.
 */
class AutoDetectVisibilityTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    // ---- bare @JsonProperty on a private field opts in ----

    public static class BareOptIn {
        @JsonProperty // bare: no name, just detect
        private String secret;

        public BareOptIn() {}

        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
    }

    @Test
    void bareJsonPropertyOptsInPrivateField() {
        BareOptIn t = mapper.fromJson("{\"secret\":\"s\"}", BareOptIn.class);
        assertEquals("s", t.getSecret());
        assertEquals("{\"secret\":\"s\"}", mapper.toJson(t));
    }

    // ---- @JsonAutoDetect fieldVisibility = ANY ----

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class AllFields {
        private String name;
        private int count;

        public AllFields() {}

        public String getName() { return name; }
        public void setName(String n) { this.name = n; }
    }

    @Test
    void fieldVisibilityAnyDetectsPrivateFields() {
        AllFields t = mapper.fromJson("{\"name\":\"x\",\"count\":5}", AllFields.class);
        assertEquals("x", t.getName());
        // Private field without accessors: detected via fieldVisibility.
        try {
            var f = AllFields.class.getDeclaredField("count");
            f.setAccessible(true);
            assertEquals(5, f.get(t));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        // Serialization
        String json = mapper.toJson(t);
        assertTrue(json.contains("\"name\":\"x\""), json);
        assertTrue(json.contains("\"count\":5"), json);
    }

    // ---- default (PUBLIC_ONLY): private fields stay dropped ----

    public static class DefaultVisibility {
        private String name;
        public String visible;

        public DefaultVisibility() {}
    }

    @Test
    void defaultVisibilityKeepsOnlyPublic() {
        DefaultVisibility t = mapper.fromJson(
                "{\"name\":\"x\",\"visible\":\"v\"}", DefaultVisibility.class);
        assertNull(t.name); // private, no @JsonProperty -> dropped
        assertEquals("v", t.visible);
    }

    // ---- NON_PRIVATE extends to package + protected ----

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.NON_PRIVATE)
    public static class NonPrivate {
        private String hidden;
        String packaged; // package-private
        protected String guarded;

        public NonPrivate() {}
    }

    @Test
    void nonPrivateDetectsPackageAndProtected() {
        NonPrivate t = mapper.fromJson(
                "{\"packaged\":\"p\",\"guarded\":\"g\",\"hidden\":\"h\"}", NonPrivate.class);
        assertEquals("p", t.packaged);
        assertEquals("g", t.guarded);
        try {
            var f = NonPrivate.class.getDeclaredField("hidden");
            f.setAccessible(true);
            assertNull(f.get(t)); // still private, still dropped
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        String json = mapper.toJson(t);
        assertTrue(json.contains("\"packaged\":\"p\""), json);
        assertTrue(json.contains("\"guarded\":\"g\""), json);
        // Private field must STAY dropped under NON_PRIVATE (review finding 2).
        assertTrue(!json.contains("hidden"), json);
    }

    // ---- getterVisibility = NONE suppresses getters, falls to fields ----

    @JsonAutoDetect(getterVisibility = JsonAutoDetect.Visibility.NONE,
            fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class GetterSuppressed {
        public String name;

        public GetterSuppressed() {}

        public String getName() { return name; }
    }

    @Test
    void noneGetterVisibilityKeepsFieldDetection() {
        GetterSuppressed t = mapper.fromJson("{\"name\":\"s\"}", GetterSuppressed.class);
        assertEquals("s", t.name);
        // Getter suppression doesn't REMOVE the property: the field still binds
        // (Jackson parity: NONE suppresses auto-detection of the method, but
        // explicit fields are detected via fieldVisibility).
    }

    // ---- bare @JsonProperty does NOT clobber naming strategy ----

    @io.hyperfoil.tools.jjq.mapper.JqNaming(io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.SNAKE_CASE)
    public static class NamedWithBare {
        @JsonProperty(required = true)
        private String firstName;

        public NamedWithBare() {}

        public String getFirstName() { return firstName; }
    }

    @Test
    void bareJsonPropertyKeepsNamingStrategy() {
        // The naming strategy transforms firstName -> first_name;
        // bare @JsonProperty opts the private field in without resetting
        // the name back to the raw Java field name (review finding 1).
        NamedWithBare t = mapper.fromJson(
                "{\"first_name\":\"ann\"}", NamedWithBare.class);
        assertEquals("ann", t.getFirstName());
        assertEquals("{\"first_name\":\"ann\"}", mapper.toJson(t));
    }

    // ---- bare @JsonProperty on a record with no other annotations ----

    public static class Nested {
        @JsonProperty
        private String inner;

        public Nested() {}
    }

    @Test
    void bareJsonPropertyInPojo() {
        Nested t = mapper.fromJson("{\"inner\":\"v\"}", Nested.class);
        try {
            var f = Nested.class.getDeclaredField("inner");
            f.setAccessible(true);
            assertEquals("v", f.get(t));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
