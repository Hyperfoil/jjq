package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Class-level annotation inheritance from superclasses (issue #290, finding
 * 4): @JsonInclude, @JsonNaming (via naming strategies),
 * @JsonAutoDetect(fieldVisibility), and @JsonIgnoreProperties on a
 * superclass apply to subclasses, matching Jackson's AnnotatedClass.
 */
class AnnotationInheritanceTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    // ---- @JsonInclude(NON_NULL) on a base class ----

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static abstract class IncludeBase {}

    public static class IncludeChild extends IncludeBase {
        public String present;
        public String absent;

        public IncludeChild() {}
    }

    @Test
    void jsonIncludeInheritedFromSuperclass() {
        IncludeChild t = new IncludeChild();
        t.present = "set";
        assertEquals("{\"present\":\"set\"}", mapper.toJson(t));
    }

    // ---- @JsonAutoDetect(fieldVisibility = ANY) on a base class ----

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static abstract class FieldVisibilityBase {}

    public static class FieldChild extends FieldVisibilityBase {
        private String hidden;

        public FieldChild() {}
    }

    @Test
    void fieldVisibilityInheritedFromSuperclass() {
        FieldChild t = mapper.fromJson("{\"hidden\":\"x\"}", FieldChild.class);
        try {
            var f = FieldChild.class.getDeclaredField("hidden");
            f.setAccessible(true);
            assertEquals("x", f.get(t));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // ---- @JsonIgnoreProperties(ignoreUnknown) on a base class ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static abstract class LenientBase {}

    public static class LenientChild extends LenientBase {
        public String known;

        public LenientChild() {}
    }

    @Test
    void ignoreUnknownInheritedFromSuperclass() {
        JqMapper strict = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .failOnUnknownProperties(true)
                .build();
        LenientChild t = strict.fromJson(
                "{\"known\":\"v\",\"unknown\":1}", LenientChild.class);
        assertEquals("v", t.known);
    }

    // ---- @JsonInclude overridden by subclass ----

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public static abstract class OverrideBase {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class OverrideChild extends OverrideBase {
        public String a;
        public String b;

        public OverrideChild() {}
    }

    @Test
    void subclassAnnotationBeatsSuperclass() {
        OverrideChild t = new OverrideChild();
        t.a = "x";
        assertEquals("{\"a\":\"x\"}", mapper.toJson(t));
    }

    // ---- native @io.hyperfoil.tools.jjq.mapper.JqInclude inheritance ----

    @io.hyperfoil.tools.jjq.mapper.JqInclude(io.hyperfoil.tools.jjq.mapper.JqInclude.Include.NON_NULL)
    public static abstract class NativeBase {}

    public static class NativeChild extends NativeBase {
        public String set;
        public String unset;

        public NativeChild() {}
    }

    @Test
    void nativeJqIncludeInheritedFromSuperclass() {
        NativeChild t = new NativeChild();
        t.set = "v";
        assertEquals("{\"set\":\"v\"}", mapper.toJson(t));
    }
}
