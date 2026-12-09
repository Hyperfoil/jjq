package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonProperty.Access;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqId;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;

import org.junit.jupiter.api.Test;

/**
 * Correctness pins for the four Jackson-annotation bugs (issue #285):
 * empty {@code @JsonPOJOBuilder(withPrefix = "")},
 * {@code @JsonIgnoreProperties(ignoreUnknown/allowGetters/allowSetters)},
 * {@code @JsonCreator(mode = ...)} plus non-public static factories, and
 * {@code @JqId} cross-type identity collision.
 */
class JacksonAnnotationBridgeBugTest {

    private static JqMapper strict() {
        return JqMapper.builder().bridge(new JacksonAnnotationBridge())
                .failOnUnknownProperties(true).build();
    }

    // ------------------------------------------------------------------
    // 1. @JsonPOJOBuilder(withPrefix = "") — Lombok @Builder / @Jacksonized
    // ------------------------------------------------------------------

    @tools.jackson.databind.annotation.JsonDeserialize(builder = FluentAnnotated.FluentBuilder.class)
    public static class FluentAnnotated {
        public String name;
        public int count;

        @tools.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "")
        public static class FluentBuilder {
            private String name;
            private int count;

            public FluentBuilder name(String v) { this.name = v; return this; }
            public FluentBuilder count(int v) { this.count = v; return this; }
            public FluentAnnotated build() {
                FluentAnnotated d = new FluentAnnotated();
                d.name = name;
                d.count = count;
                return d;
            }
        }
    }

    @Test
    void emptyWithPrefixBindsFluentSetterNames() {
        FluentAnnotated bound = strict().fromJson("{\"name\":\"n\",\"count\":2}", FluentAnnotated.class);
        assertEquals("n", bound.name);
        assertEquals(2, bound.count);
    }

    // ------------------------------------------------------------------
    // 2. @JsonIgnoreProperties
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LenientDto {
        public String name;
    }

    public static class StrictDto {
        public String name;
    }

    @Test
    void ignoreUnknownOptsTheTypeOutOfStrictRejection() {
        JqMapper strict = strict();
        LenientDto lenient = strict.fromJson("{\"name\":\"x\",\"extra\":1}", LenientDto.class);
        assertEquals("x", lenient.name);
        // Without the annotation the same document fails (control).
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"x\",\"extra\":1}", StrictDto.class));
    }

    /** allowSetters re-admits the listed field for deserialization only. */
    @JsonIgnoreProperties(value = "hidden", allowSetters = true)
    public static class AllowSettersDto {
        public String hidden;
        public String name;
    }

    @Test
    void allowSettersRebindsTheListedFieldForDeserialization() {
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        AllowSettersDto bound = mapper.fromJson("{\"hidden\":\"h\",\"name\":\"n\"}", AllowSettersDto.class);
        assertEquals("h", bound.hidden, "allowSetters re-admits the field on deser");
        assertEquals("n", bound.name);
        // Serialization still ignores the listed name.
        assertEquals("{\"name\":\"n\"}", mapper.toJson(bound));
    }

    /** allowGetters re-admits the listed field for serialization only. */
    @JsonIgnoreProperties(value = "hidden", allowGetters = true)
    public static class AllowGettersDto {
        public String hidden;
        public String name;
    }

    @Test
    void allowGettersReserializesTheListedField() {
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        AllowGettersDto dto = mapper.fromJson("{\"hidden\":\"h\",\"name\":\"n\"}", AllowGettersDto.class);
        // allowGetters re-admits ONLY the serialization direction: the
        // field stays ignored on deserialization (input "h" not bound) but
        // the mapping carries it, so it serializes its default.
        assertEquals("n", dto.name);
        assertEquals(null, dto.hidden, "deser keeps ignoring the listed field");
        assertEquals("{\"hidden\":null,\"name\":\"n\"}", mapper.toJson(dto),
                "allowGetters re-admits the field for serialization");
    }

    // ------------------------------------------------------------------
    // 3. @JsonCreator mode + non-public static factories
    // ------------------------------------------------------------------

    /** PROPERTIES with one explicitly named parameter: binds the property. */
    public static class ModeProperties {
        public final String name;

        @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
        ModeProperties(@JsonProperty("name") String name) {
            this.name = name;
        }
    }

    @Test
    void explicitPropertiesModeBeatsTheDelegatingInference() {
        // Before the fix: one named parameter inferred DELEGATING, binding
        // the whole document {"name":"direct"} as the argument's string.
        ModeProperties bound = strict().fromJson("{\"name\":\"direct\"}", ModeProperties.class);
        assertEquals("direct", bound.name);
    }

    /** DELEGATING with an explicitly named parameter: binds the whole document. */
    public static class ModeDelegating {
        public final String raw;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static ModeDelegating of(@JsonProperty("decoy") String whole) {
            return new ModeDelegating(whole);
        }

        ModeDelegating(String raw) {
            this.raw = raw;
        }
    }

    @Test
    void explicitDelegatingModeBeatsThePropertiesInference() {
        // Before the fix: the explicitly named parameter inferred PROPERTIES,
        // so a scalar document failed the object-shape gate instead of
        // binding the whole document as the delegating argument.
        ModeDelegating bound = strict().fromJson("\"whole-doc\"", ModeDelegating.class);
        assertEquals("whole-doc", bound.raw,
                "DELEGATING mode binds the whole document despite the explicit name");
    }

    /** Package-private static factory: getDeclaredMethods territory. */
    public static class PackagePrivateFactory {
        public final int v;

        private PackagePrivateFactory(int v) {
            this.v = v;
        }

        @JsonCreator
        static PackagePrivateFactory parse(int v) {
            return new PackagePrivateFactory(v);
        }
    }

    @Test
    void packagePrivateStaticFactoryBinds() {
        PackagePrivateFactory bound = strict().fromJson("7", PackagePrivateFactory.class);
        assertEquals(7, bound.v);
    }

    // ------------------------------------------------------------------
    // 4. @JqId cross-type identity collision
    // ------------------------------------------------------------------

    @JqId("id")
    public static class User {
        public String id;
        public String name;
    }

    @JqId("id")
    public static class Order {
        public String id;
        public String item;
        public User buyer;
    }

    @Test
    void crossTypeSharedIdsNeverCollide() {
        // User(id=1) nested inside Order(id=1): the flat id-scope keyed by
        // the raw wire id alone made the buyer hit Order's entry and
        // ClassCastException before the fix.
        Order order = strict().fromJson(
                "{\"id\":\"1\",\"item\":\"i\",\"buyer\":{\"id\":\"1\",\"name\":\"ann\"}}",
                Order.class);
        assertEquals("1", order.id);
        assertEquals("ann", order.buyer.name);
    }

    /** Same-type identity still works: repeats resolve to the first bind. */
    @JqId("id")
    public static class Node {
        public String id;
        public Node next;
    }

    @Test
    void sameTypeIdentityReferencesStillResolve() {
        Node node = strict().fromJson(
                "{\"id\":\"a\",\"next\":{\"id\":\"a\"}}", Node.class);
        assertEquals("a", node.next.id);
        assertEquals(node, node.next, "same-type id reuse resolves to the first instance");
    }
}
