package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@code @JqRootName} with the mapper's {@code wrapRootValue}/
 * {@code unwrapRootValue} switches (issue #291): the JSON document writers
 * envelope the value under the root name, the JSON readers require and
 * strip it, and the tree APIs stay structural.
 */
class RootNameTest {

    @JqRootName("user")
    public record Named(String name) {}

    public record Plain(String name) {}

    private final JqMapper wrapped = JqMapper.builder().wrapRootValue(true).build();
    private final JqMapper unwrapped = JqMapper.builder().unwrapRootValue(true).build();
    private final JqMapper both = JqMapper.builder()
            .wrapRootValue(true).unwrapRootValue(true).build();

    @Test
    void wrapUsesDeclaredRootName() {
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", wrapped.toJson(new Named("Bob")));
        assertEquals("{\"user\":{\"name\":\"Bob\"}}",
                new String(wrapped.toJsonBytes(new Named("Bob")), StandardCharsets.UTF_8));
    }

    @Test
    void wrapFallsBackToSimpleClassName() {
        assertEquals("{\"Plain\":{\"name\":\"Bob\"}}", wrapped.toJson(new Plain("Bob")));
    }

    @Test
    void wrapNullStaysBare() {
        assertEquals("null", wrapped.toJson(null));
        assertEquals("null", new String(wrapped.toJsonBytes(null), StandardCharsets.UTF_8));
    }

    @Test
    void wrapAppliesToScalarsAndCollections() {
        // Runtime class simple name, Jackson parity.
        assertEquals("{\"String\":\"hi\"}", wrapped.toJson("hi"));
        List<Named> list = new ArrayList<>();
        list.add(new Named("Bob"));
        assertEquals("{\"ArrayList\":[{\"name\":\"Bob\"}]}", wrapped.toJson(list));
    }

    @Test
    void unwrapStripsDeclaredRootName() {
        Named named = unwrapped.fromJson("{\"user\":{\"name\":\"Bob\"}}", Named.class);
        assertEquals("Bob", named.name());
        assertEquals("Bob", unwrapped.fromJsonStrict(
                "{\"user\":{\"name\":\"Bob\"}}".getBytes(StandardCharsets.UTF_8), Named.class).name());
    }

    @Test
    void unwrapFallsBackToSimpleClassName() {
        assertEquals("Bob", unwrapped.fromJson("{\"Plain\":{\"name\":\"Bob\"}}", Plain.class).name());
    }

    @Test
    void unwrapRejectsWrongRootName() {
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> unwrapped.fromJson("{\"other\":{\"name\":\"Bob\"}}", Named.class));
        assertTrue(e.getMessage().contains("Root name 'other' does not match expected ('user')"),
                e.getMessage());
    }

    @Test
    void unwrapRejectsExtraProperties() {
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> unwrapped.fromJson(
                        "{\"user\":{\"name\":\"Bob\"},\"extra\":1}", Named.class));
        assertTrue(e.getMessage().contains("single-property"), e.getMessage());
    }

    @Test
    void unwrapRejectsNonObjectDocuments() {
        assertThrows(JqMapperException.class,
                () -> unwrapped.fromJson("[{\"name\":\"Bob\"}]", Named.class));
    }

    @Test
    void unwrapNullStaysNull() {
        assertNull(unwrapped.fromJson("null", Named.class));
    }

    @Test
    void treeApisStayStructural() {
        // toJqValue does not envelope; fromJqValue does not unwrap. The
        // tree converts between Java and JqValue directly (it also serves
        // nested-value dispatch).
        JqMapper structural = JqMapper.builder()
                .wrapRootValue(true).unwrapRootValue(true).build();
        var tree = structural.toJqValue(new Named("Bob"));
        assertEquals("{\"name\":\"Bob\"}", tree.toJsonString());
        Named named = structural.fromJqValue(tree, Named.class);
        assertEquals("Bob", named.name());
    }

    @Test
    void roundTripThroughBothSwitches() {
        Named named = both.fromJson("{\"user\":{\"name\":\"Bob\"}}", Named.class);
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", both.toJson(named));
    }

    @Test
    void slicesUnwrap() {
        byte[] doc = "  {\"user\":{\"name\":\"Bob\"}}  ".getBytes(StandardCharsets.UTF_8);
        // Slice over the envelope (leading whitespace included).
        Named named = unwrapped.fromJsonStrict(doc, 2, doc.length - 4, Named.class);
        assertEquals("Bob", named.name());
    }

    @Test
    void genericTypeUnwrapsByRawClassName() {
        // List target: root name resolves from the declared raw class, so
        // the envelope key is "List" (Jackson parity).
        Object bound = unwrapped.fromJson("{\"List\":[{\"name\":\"Bob\"}]}",
                new TypeRef<List<Named>>() {}.type());
        assertEquals(1, ((List<?>) bound).size());
    }

    /** Minimal TypeReference-alike for the Type overload (no deps). */
    private abstract static class TypeRef<T> {
        java.lang.reflect.Type type() {
            return ((java.lang.reflect.ParameterizedType) getClass().getGenericSuperclass())
                    .getActualTypeArguments()[0];
        }
    }
}
