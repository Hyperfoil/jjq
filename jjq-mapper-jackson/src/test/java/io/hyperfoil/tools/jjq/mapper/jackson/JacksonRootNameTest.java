package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonRootName;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;

/**
 * {@code @JsonRootName} parity (issue #291) with WRAP_ROOT_VALUE /
 * UNWRAP_ROOT_VALUE: the envelope key comes from the annotation, else the
 * simple class name; null stays bare; readers require exactly one property
 * with the expected name.
 */
class JacksonRootNameTest {

    @JsonRootName("user")
    public record Named(String name) {}

    public record Plain(String name) {}

    private final JqMapper wrapped = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .wrapRootValue(true)
            .build();

    private final JqMapper unwrapped = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .unwrapRootValue(true)
            .build();

    @Test
    void wrapUsesJacksonRootName() {
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", wrapped.toJson(new Named("Bob")));
    }

    @Test
    void wrapFallsBackToSimpleClassName() {
        assertEquals("{\"Plain\":{\"name\":\"Bob\"}}", wrapped.toJson(new Plain("Bob")));
    }

    @Test
    void unwrapUsesJacksonRootName() {
        assertEquals("Bob", unwrapped.fromJson("{\"user\":{\"name\":\"Bob\"}}", Named.class).name());
    }

    @Test
    void unwrapRejectsWrongRootName() {
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> unwrapped.fromJson("{\"account\":{\"name\":\"Bob\"}}", Named.class));
        assertTrue(e.getMessage().contains("Root name 'account' does not match expected ('user')"),
                e.getMessage());
    }

    @Test
    void unwrapListEnvelope() {
        // Declared raw type List: the envelope key is "List".
        List<?> bound = unwrapped.fromJson("{\"List\":[{\"name\":\"Bob\"}]}",
                new TypeRef<List<Named>>() {}.type());
        assertEquals(1, bound.size());
    }

    @Test
    void nullStaysBare() {
        assertNull(unwrapped.fromJson("null", Named.class));
        assertEquals("null", wrapped.toJson(null));
    }

    /** Minimal TypeReference-alike for the Type overload (no deps). */
    private abstract static class TypeRef<T> {
        java.lang.reflect.Type type() {
            return ((java.lang.reflect.ParameterizedType) getClass().getGenericSuperclass())
                    .getActualTypeArguments()[0];
        }
    }
}
