package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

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
        // The schema consumers see the downgrade too (round-2 review).
        assertEquals(io.hyperfoil.tools.jjq.mapper.BindingSchema.UnknownPolicy.IGNORE_UNKNOWN,
                strict.bindingSchemaFor(LenientDto.class).unknownPolicy());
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

    /**
     * PROPERTIES on a 1-component record's canonical constructor with NO
     * @JsonProperty — the discriminating shape (issue #285 review): records
     * always carry parameter names, so pre-fix the single-unnamed-parameter
     * inference classified this DELEGATING and failed the object shape gate;
     * the explicit mode now binds the property.
     */
    public record ModePropertiesRecord(String name) {
        // On the compact constructor — @JsonCreator targets METHOD/CONSTRUCTOR,
        // so a component annotation lands on the instance accessor instead
        // (round-2 review) and never reaches resolveJsonCreator.
        @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
        public ModePropertiesRecord {}
    }

    @Test
    void explicitPropertiesModeBeatsTheDelegatingInference() {
        // Records carry parameter names, so the single unnamed parameter
        // made the pre-fix inference classify this DELEGATING and reject
        // the object document; the explicit mode binds the property.
        ModePropertiesRecord bound = strict().fromJson("{\"name\":\"direct\"}", ModePropertiesRecord.class);
        assertEquals("direct", bound.name);
    }

    /**
     * PROPERTIES on a 1-arg POJO constructor without @JsonProperty and
     * without -parameters: no parameter name is derivable, so an explicit
     * properties mode fails with a naming error — never silently binding
     * the whole document as a delegating argument.
     */
    public static class UnnamedProperties {
        public final String name;

        @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
        UnnamedProperties(String name) {
            this.name = name;
        }
    }

    @Test
    void unnamedPropertiesModeFailsOnTheMissingName() {
        // A scalar document pre-fix silently bound via the DELEGATING
        // inference (round-2 review: an object throws on both sides); the
        // explicit PROPERTIES mode must fail on the underivable name.
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> strict().fromJson("\"x\"", UnnamedProperties.class));
        assertTrue(e.getMessage().contains("needs an explicit name"), e.getMessage());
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

    // ------------------------------------------------------------------
    // Review: subclass annotations & creator inheritance
    // ------------------------------------------------------------------

    /** The subclass annotation must ignore the superclass-declared secret. */
    public static class IgnoreBase {
        public String secret;
        public String name;
    }

    @JsonIgnoreProperties("secret")
    public static class IgnoreSub extends IgnoreBase { }

    @Test
    void subclassAnnotationIgnoresInheritedSuperclassFields() {
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        IgnoreSub bound = mapper.fromJson("{\"secret\":\"s\",\"name\":\"n\"}", IgnoreSub.class);
        assertEquals(null, bound.secret, "subclass @JsonIgnoreProperties covers the inherited field");
        assertEquals("n", bound.name);
        assertEquals("{\"name\":\"n\"}", mapper.toJson(bound));
    }

    /** Directional subclass annotation on an inherited field. */
    @JsonIgnoreProperties(value = "secret", allowSetters = true)
    public static class AllowSettersSub extends IgnoreBase { }

    @Test
    void subclassAllowSettersRebindsTheInheritedField() {
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        AllowSettersSub bound = mapper.fromJson("{\"secret\":\"s\",\"name\":\"n\"}", AllowSettersSub.class);
        assertEquals("s", bound.secret, "subclass allowSetters re-admits the inherited field");
        assertEquals("n", bound.name);
        assertEquals("{\"name\":\"n\"}", mapper.toJson(bound),
                "serialization keeps ignoring the listed name");
    }

    /** The superclass factory must not bind the subclass. */
    public static class FactoryParent {
        public final int v;

        protected FactoryParent(int v) {
            this.v = v;
        }

        @JsonCreator
        static FactoryParent of(int v) {
            return new FactoryParent(v);
        }
    }

    public static class FactoryChild extends FactoryParent {
        public final String tag = "t";

        public FactoryChild() {
            super(0);
        }
    }

    @Test
    void superclassFactoriesDoNotBindSubclasses() {
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        // The parent's own factory still binds the parent...
        FactoryParent parent = mapper.fromJson("5", FactoryParent.class);
        assertEquals(5, parent.v);
        // ... and the child binds through its no-arg constructor instead of
        // stealing Parent.of (which must return Child).
        FactoryChild child = mapper.fromJson("{}", FactoryChild.class);
        assertEquals("t", child.tag);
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
