package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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



    // ---- member-walk completeness and determinism (#288 review) ----

    public interface ParentIfaceMixin {
        @JsonProperty("iface-renamed")
        String getBaseThing();
    }

    public interface ChildIfaceMixin extends ParentIfaceMixin {
    }

    public static class IfaceTarget {
        public String baseThing;

        public IfaceTarget() {}
    }

    @Test
    void superInterfaceMixinMetadataResolves() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(IfaceTarget.class, ChildIfaceMixin.class)
                .build();
        IfaceTarget t = mapper.fromJson("{\"iface-renamed\":\"v\"}", IfaceTarget.class);
        assertEquals("v", t.baseThing);
        assertEquals("{\"iface-renamed\":\"v\"}", mapper.toJson(t));
    }

    public interface AccessorStyleMixin {
        @JsonProperty("accessor-renamed")
        String accountName();
    }

    public static class AccessorTarget {
        public String accountName;

        public AccessorTarget() {}
    }

    @Test
    void recordStyleMixinAccessorResolves() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(AccessorTarget.class, AccessorStyleMixin.class)
                .build();
        AccessorTarget t = mapper.fromJson(
                "{\"accessor-renamed\":\"v\"}", AccessorTarget.class);
        assertEquals("v", t.accountName);
        assertEquals("{\"accessor-renamed\":\"v\"}", mapper.toJson(t));
    }

    public static abstract class OrderMixin {
        @JsonProperty("from-setter")
        public void setRain(String v) { }

        @JsonProperty("from-getter")
        public String getRain() { return null; }
    }

    public static class OrderTarget {
        public String rain;

        public OrderTarget() {}
    }

    @Test
    void mixinGetterMetadataBeatsSetter() {
        // Deterministic member order: reads precede writes regardless of
        // getDeclaredMethods order, so a getter rename wins over a setter
        // rename for the same property.
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(OrderTarget.class, OrderMixin.class)
                .build();
        OrderTarget t = mapper.fromJson("{\"from-getter\":\"r\"}", OrderTarget.class);
        assertEquals("r", t.rain);
        assertEquals("{\"from-getter\":\"r\"}", mapper.toJson(t));
    }
    // ---- @JsonIgnore survives and splits under mix-ins (#288 review) ----

    public static class GetterIgnoreTarget {
        private String secret;
        private String note;

        public GetterIgnoreTarget() {}

        @JsonIgnore
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }
    }

    public static abstract class GetterIgnoreMixin {
        @JsonProperty("sec")
        private String secret;
    }

    @Test
    void targetGetterIgnoreSurvivesMixinTouch() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(GetterIgnoreTarget.class, GetterIgnoreMixin.class)
                .build();
        GetterIgnoreTarget t = mapper.fromJson(
                "{\"sec\":\"s\",\"note\":\"n\"}", GetterIgnoreTarget.class);
        assertEquals("s", t.getSecret());
        assertEquals("n", t.getNote());
        // The target's own getter @JsonIgnore still suppresses ser.
        assertEquals("{\"note\":\"n\"}", mapper.toJson(t));
    }

    public record SecretRecord(@JsonIgnore String secret, String note) {}

    public static abstract class SecretRecordMixin {
        @JsonProperty("sec")
        private String secret;
    }

    @Test
    void targetRecordComponentIgnoreSurvivesMixinTouch() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(SecretRecord.class, SecretRecordMixin.class)
                .build();
        SecretRecord r = mapper.fromJson(
                "{\"sec\":\"s\",\"note\":\"n\"}", SecretRecord.class);
        // Target-first: the component's own @JsonIgnore wins over the
        // mix-in rename opt-in — never bound.
        assertNull(r.secret());
        assertEquals("n", r.note());
        assertEquals("{\"note\":\"n\"}", mapper.toJson(r));
    }

    public static class SplitTarget {
        private String password;
        private String note;

        public SplitTarget() {}

        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }
    }

    public interface SplitMixin {
        @JsonIgnore
        String getPassword();
    }

    @Test
    void mixinGetterIgnoreSuppressesSerOnly() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(SplitTarget.class, SplitMixin.class)
                .build();
        SplitTarget t = mapper.fromJson(
                "{\"password\":\"p\",\"note\":\"n\"}", SplitTarget.class);
        // Interface-style mix-in getter @JsonIgnore: ser-only. The setter
        // direction still binds.
        assertEquals("p", t.getPassword());
        assertEquals("{\"note\":\"n\"}", mapper.toJson(t));
    }

    // ---- ignoreUnknown through a mix-in (#288 review) ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static abstract class LenientMixin {
    }

    @Test
    void ignoreUnknownThroughMixinInStrictMode() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(ExternalUser.class, LenientMixin.class)
                .failOnUnknownProperties(true)
                .build();
        ExternalUser u = mapper.fromJson(
                "{\"displayName\":\"ann\",\"zzz\":1}", ExternalUser.class);
        assertEquals("ann", u.getDisplayName());
        // The strict schema route honors the mixed-in opt-out too.
        ExternalUser s = mapper.fromJsonStrict(
                "{\"displayName\":\"ann\",\"zzz\":1}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8), ExternalUser.class);
        assertEquals("ann", s.getDisplayName());
        // Without the mix-in the same strict mapper fails on zzz.
        JqMapper strict = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .failOnUnknownProperties(true)
                .build();
        assertThrows(Exception.class, () -> strict.fromJson(
                "{\"displayName\":\"ann\",\"zzz\":1}", ExternalUser.class));
    }

    // ---- a mix-in @JsonProperty opts in an accessorless private (#288 review) ----

    public static class ClosedTarget {
        private String stash;

        public ClosedTarget() {}
    }

    public static abstract class ClosedMixin {
        @JsonProperty("stash-name")
        private String stash;
    }

    @Test
    void mixinBridgeRenameOptsInAccessorlessPrivateField() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(ClosedTarget.class, ClosedMixin.class)
                .build();
        ClosedTarget t = mapper.fromJson("{\"stash-name\":\"s\"}", ClosedTarget.class);
        try {
            var f = ClosedTarget.class.getDeclaredField("stash");
            f.setAccessible(true);
            assertEquals("s", f.get(t));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        assertEquals("{\"stash-name\":\"s\"}", mapper.toJson(t));
    }

    // ---- target bridge annotations beat mix-in native ones (#288 review order) ----

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    public static class BridgeIncludeTarget {
        public String a;
        public int zero;

        public BridgeIncludeTarget() {}
    }

    @io.hyperfoil.tools.jjq.mapper.JqInclude(io.hyperfoil.tools.jjq.mapper.JqInclude.Include.NON_NULL)
    public static abstract class NonNullMixin {
    }

    @Test
    void targetBridgeIncludeBeatsMixinNativeInclude() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(BridgeIncludeTarget.class, NonNullMixin.class)
                .build();
        BridgeIncludeTarget t = mapper.fromJson("{\"a\":\"x\"}", BridgeIncludeTarget.class);
        assertEquals("x", t.a);
        // The target's own bridge @JsonInclude(NON_DEFAULT) wins over the
        // mix-in's native @JqInclude(NON_NULL): resolution goes target
        // (native then bridge) IN FULL before the mix-in, so zero stays
        // omitted. The old interleave let the mix-in native win and
        // emitted the zero.
        assertEquals("{\"a\":\"x\"}", mapper.toJson(t));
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
