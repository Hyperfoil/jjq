package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * Jackson-annotation mix-ins (issue #288): {@code addMixIn} attaches
 * {@code @JsonProperty}/{@code @JsonIgnore} member metadata,
 * {@code @JsonIgnoreProperties} class metadata, and
 * {@code @JsonTypeInfo} family declarations to types whose source you
 * cannot annotate — resolved through the same bridge element scan as
 * target-side placements, target-first.
 */
class JacksonMixInTest {

    // ---- third-party-style target: no annotations ----

    public static class ExternalUser {
        private String displayName;
        private String password;
        private String legacyField;

        public ExternalUser() {}

        public String getDisplayName() { return displayName; }
        public void setDisplayName(String displayName) { this.displayName = displayName; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getLegacyField() { return legacyField; }
        public void setLegacyField(String legacyField) { this.legacyField = legacyField; }
    }

    public static abstract class ExternalUserMixin {
        @JsonProperty("display-name")
        private String displayName;

        @JsonIgnore
        private String password;
    }

    @JsonIgnoreProperties({"legacyField"})
    public static abstract class ExternalUserClassMixin {
    }

    // ---- polymorphic family declared on a mix-in ----

    public interface Shape {}

    public static class Circle implements Shape {
        public double radius;

        public Circle() {}
    }

    public static class Square implements Shape {
        public double side;

        public Square() {}
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY,
            property = "kind")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Circle.class, name = "circle"),
            @JsonSubTypes.Type(value = Square.class, name = "square")
    })
    public interface ShapeMixin {
    }

    @Test
    void renamesAndIgnoresThroughMixin() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(ExternalUser.class, ExternalUserMixin.class)
                .build();
        ExternalUser u = mapper.fromJson(
                "{\"display-name\":\"ann\",\"password\":\"p\",\"legacyField\":\"l\"}",
                ExternalUser.class);
        assertEquals("ann", u.getDisplayName());
        assertNull(u.getPassword());
        assertEquals("l", u.getLegacyField());
        assertEquals("{\"display-name\":\"ann\",\"legacyField\":\"l\"}", mapper.toJson(u));
    }

    @Test
    void classLevelIgnorePropertiesThroughMixin() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(ExternalUser.class, ExternalUserClassMixin.class)
                .build();
        ExternalUser u = mapper.fromJson(
                "{\"displayName\":\"ann\",\"legacyField\":\"dropped\"}", ExternalUser.class);
        assertEquals("ann", u.getDisplayName());
        assertNull(u.getLegacyField());
        // password has no ignore in this variant: it serializes as null.
        // legacyField is class-level ignored for both directions.
        assertEquals("{\"displayName\":\"ann\",\"password\":null}", mapper.toJson(u));
    }

    // ---- the target's own accessor annotations must keep winning when a
    // ---- mix-in is registered (bridge element-stack ordering) ----

    public static class PartialTarget {
        private String title;

        public PartialTarget() {}

        @JsonProperty("target-title")
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
    }

    public static abstract class PartialMixin {
        @JsonProperty("mixin-title")
        private String title;
    }

    @Test
    void targetAccessorAnnotationBeatsMixIn() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(PartialTarget.class, PartialMixin.class)
                .build();
        PartialTarget t = mapper.fromJson("{\"target-title\":\"t\"}", PartialTarget.class);
        assertEquals("t", t.getTitle());
        assertEquals("{\"target-title\":\"t\"}", mapper.toJson(t));
        // A mix-in-only doc key does not bind: the target getter's rename
        // won the element-stack order.
        assertNull(mapper.fromJson("{\"mixin-title\":\"m\"}", PartialTarget.class).getTitle());
    }

    @Test
    void polymorphicFamilyDeclaredOnMixin() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(Shape.class, ShapeMixin.class)
                .build();
        Object bound = mapper.fromJson("{\"kind\":\"circle\",\"radius\":2}", Shape.class);
        assertTrue(bound instanceof Circle, String.valueOf(bound));
        assertEquals(2.0, ((Circle) bound).radius);
        Object square = mapper.fromJson("{\"kind\":\"square\",\"side\":4}", Shape.class);
        assertTrue(square instanceof Square, String.valueOf(square));
        assertEquals(4.0, ((Square) square).side);
    }
}
