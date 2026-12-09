package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Generic bean type binding (issue #283): a parameterized target
 * ({@code TypeToken<Page<Order>>}, a REST entity type, or a nested field)
 * binds the owner class's type variables, so field declarations
 * {@code List<T>}, {@code Map<String, T>}, {@code Optional<T>}, {@code T},
 * and {@code T[]} resolve to their argument types instead of erasing to
 * {@code Object} (which handed callers {@code LinkedHashMap} values and
 * {@code ClassCastException} on typed access).
 */
class GenericBeanBindingTest {

    private final JqMapper mapper = JqMapper.create();

    public record Order(String id, int qty) {}

    public record Page<T>(List<T> items, long total) {}

    public record ApiResponse<T>(T data, String status) {}

    public static class Wrapper<T> {
        public List<T> items;
        public Map<String, T> byKey;
        public Optional<T> maybe;
        public T single;
        public T[] array;
    }

    /** Wildcard-typed holder: the upper bound drives element binding. */
    public record WildcardPage(List<? extends Order> items) {}

    @Test
    void pageOfOrdersBindsTypedElements() {
        Page<Order> page = mapper.fromJson(
                "{\"items\":[{\"id\":\"o1\",\"qty\":3},{\"id\":\"o2\",\"qty\":5}],\"total\":2}",
                new TypeToken<Page<Order>>() {}.getType());
        assertEquals(2, page.total());
        assertEquals(List.of(new Order("o1", 3), new Order("o2", 5)), page.items());
        // Typed access without casts throwing — the whole point of the fix.
        Order first = page.items().get(0);
        assertEquals("o1", first.id());
    }

    @Test
    void nestedGenericWrappersResolveTransitively() {
        ApiResponse<Page<Order>> response = mapper.fromJson(
                "{\"data\":{\"items\":[{\"id\":\"o1\",\"qty\":3}],\"total\":1},\"status\":\"ok\"}",
                new TypeToken<ApiResponse<Page<Order>>>() {}.getType());
        assertEquals("ok", response.status());
        Order order = response.data().items().get(0);
        assertEquals(new Order("o1", 3), order);
    }

    @Test
    void allFieldShapesResolveTheirVariables() {
        Wrapper<Order> wrapper = mapper.fromJson("""
                {"items":[{"id":"o1","qty":1}],
                 "byKey":{"k":{"id":"o2","qty":2}},
                 "maybe":{"id":"o3","qty":3},
                 "single":{"id":"o4","qty":4},
                 "array":[{"id":"o5","qty":5}]}
                """, new TypeToken<Wrapper<Order>>() {}.getType());
        assertEquals(new Order("o1", 1), wrapper.items.get(0));
        assertEquals(new Order("o2", 2), wrapper.byKey.get("k"));
        assertEquals(Optional.of(new Order("o3", 3)), wrapper.maybe);
        assertEquals(new Order("o4", 4), wrapper.single);
        assertEquals(1, wrapper.array.length);
        assertEquals(new Order("o5", 5), wrapper.array[0]);
    }

    @Test
    void wildcardUpperBoundDrivesElementBinding() {
        WildcardPage page = mapper.fromJson(
                "{\"items\":[{\"id\":\"o1\",\"qty\":9}]}",
                new TypeToken<WildcardPage>() {}.getType());
        Order order = page.items().get(0);
        assertEquals(new Order("o1", 9), order);
    }

    @Test
    void genericBeansSerializeFromRuntimeTypes() {
        // Serialization reads field values through getters: the runtime
        // classes drive conversion, so generic wrappers always worked —
        // pinned here so the deserialization fix never disturbs it.
        Page<Order> page = new Page<>(List.of(new Order("o1", 3)), 1);
        String json = mapper.toJson(page);
        assertTrue(json.contains("\"total\":1"), json);
        Page<Order> roundTrip = mapper.fromJson(json, new TypeToken<Page<Order>>() {}.getType());
        assertEquals(page, roundTrip);
    }

    @Test
    void siblingFieldsKeepEnclosingVariablesAfterNestedGenericBinds() {
        // The restore-around-bind trap: binding `first` (a nested generic)
        // must not consume the enclosing PairResponse's variables before
        // `second` binds — and the follow-up field reads resolve too.
        PairResponse<Page<Order>, Page<Order>> pair = mapper.fromJson(
                "{\"first\":{\"items\":[{\"id\":\"a\",\"qty\":1}],\"total\":1},"
                        + "\"second\":{\"items\":[{\"id\":\"b\",\"qty\":2}],\"total\":1}}",
                new TypeToken<PairResponse<Page<Order>, Page<Order>>>() {}.getType());
        assertEquals(new Order("a", 1), pair.first().items().get(0));
        assertEquals(new Order("b", 2), pair.second().items().get(0));
        assertEquals(1, pair.first().total());
        assertEquals(1, pair.second().total());
    }

    /** ApiResponse with TWO generic fields: the real sibling-restore pin. */
    public record PairResponse<A, B>(A first, B second) {}

    @Test
    void twoGenericFieldsBothResolve() {
        PairResponse<Page<Order>, Order> pair = mapper.fromJson(
                "{\"first\":{\"items\":[{\"id\":\"p\",\"qty\":1}],\"total\":1},"
                        + "\"second\":{\"id\":\"s\",\"qty\":2}}",
                new TypeToken<PairResponse<Page<Order>, Order>>() {}.getType());
        assertEquals(new Order("p", 1), pair.first().items().get(0));
        assertEquals(new Order("s", 2), pair.second());
    }

    @Test
    void rawClassBindsKeepErasureLeniency() {
        // Binding through the raw class (no parameterized target) keeps the
        // documented Jackson-parity leniency: T fields bind structurally.
        Page<?> raw = mapper.fromJson(
                "{\"items\":[{\"id\":\"o1\",\"qty\":3}],\"total\":1}", Page.class);
        assertEquals(1, raw.total());
        Object item = raw.items().get(0);
        // Erasure: structural map, no typed binding — same as before #283.
        assertInstanceOf(Map.class, item);
    }

    /** Wildcard with the owner's variable: List<? extends T>. */
    public record VarWildcardPage<T>(List<? extends T> items) {}

    @Test
    void wildcardWithOwnerVariableResolves() {
        VarWildcardPage<Order> page = mapper.fromJson(
                "{\"items\":[{\"id\":\"o1\",\"qty\":7}]}",
                new TypeToken<VarWildcardPage<Order>>() {}.getType());
        Order order = page.items().get(0);
        assertEquals(new Order("o1", 7), order);
    }

    /** Concrete parameterized wildcard bound: List<? extends Page<Order>>. */
    public record WildcardNestedPage(List<? extends Page<Order>> pages) {}

    @Test
    void wildcardWithParameterizedBoundResolves() {
        WildcardNestedPage nested = mapper.fromJson(
                "{\"pages\":[{\"items\":[{\"id\":\"o1\",\"qty\":1}],\"total\":1}]}",
                new TypeToken<WildcardNestedPage>() {}.getType());
        Order order = nested.pages().get(0).items().get(0);
        assertEquals(new Order("o1", 1), order);
    }

    /** Arrays of parameterized elements: T[] with T=Page<Order>. */
    public static class PageArrayHolder<T> {
        public T[] pages;
    }

    @Test
    void arrayOfParameterizedElementsResolves() {
        PageArrayHolder<Page<Order>> holder = mapper.fromJson(
                "{\"pages\":[{\"items\":[{\"id\":\"o1\",\"qty\":1}],\"total\":1}]}",
                new TypeToken<PageArrayHolder<Page<Order>>>() {}.getType());
        assertEquals(1, holder.pages.length);
        Order order = holder.pages[0].items().get(0);
        assertEquals(new Order("o1", 1), order);
    }

    @Test
    void topLevelArrayOfParameterizedElementsResolves() {
        Page<Order>[] pages = mapper.fromJson(
                "[{\"items\":[{\"id\":\"o1\",\"qty\":1}],\"total\":1}]",
                new TypeToken<Page<Order>[]>() {}.getType());
        assertEquals(1, pages.length);
        Order order = pages[0].items().get(0);
        assertEquals(new Order("o1", 1), order);
    }

    /** Generic superclass chain: Sub's T feeds Base's distinct T. */
    public static class BasePojo<T> {
        public T data;
    }

    public static class SubPojo<T> extends BasePojo<T> {
        public String tag;
    }

    @Test
    void genericSuperclassVariablesResolveThroughTheChain() {
        SubPojo<Order> sub = mapper.fromJson(
                "{\"data\":{\"id\":\"o1\",\"qty\":4},\"tag\":\"t\"}",
                new TypeToken<SubPojo<Order>>() {}.getType());
        assertEquals("t", sub.tag);
        assertEquals(new Order("o1", 4), sub.data);
    }

    /** Concrete subclass of a generic superclass: no ParameterizedType at the target. */
    public static class OrderPage extends BasePojo<Order> {
        public String label;
    }

    @Test
    void concreteSubclassBindsGenericSuperclassFields() {
        OrderPage page = mapper.fromJson(
                "{\"data\":{\"id\":\"o1\",\"qty\":5},\"label\":\"l\"}",
                OrderPage.class);
        assertEquals("l", page.label);
        assertEquals(new Order("o1", 5), page.data);
    }

    /** Plain intermediate superclass between the target and the generic base. */
    public static class ExtendedOrderPage extends OrderPage {
        public String extra;
    }

    @Test
    void plainIntermediateSuperclassIsSteppedPast() {
        ExtendedOrderPage page = mapper.fromJson(
                "{\"data\":{\"id\":\"o1\",\"qty\":6},\"label\":\"l\",\"extra\":\"e\"}",
                ExtendedOrderPage.class);
        assertEquals("e", page.extra);
        assertEquals(new Order("o1", 6), page.data);
    }

    /** Non-final Order stand-in so bounded subclasses can extend it. */
    public static class BaseOrder {
        public String id;
        public int qty;
        public BaseOrder() {}
        public BaseOrder(String id, int qty) {
            this.id = id;
            this.qty = qty;
        }
        @Override
        public boolean equals(Object o) {
            return o instanceof BaseOrder other && java.util.Objects.equals(id, other.id) && qty == other.qty;
        }
        @Override
        public int hashCode() {
            return java.util.Objects.hash(id, qty);
        }
        @Override
        public String toString() {
            return "BaseOrder[id=" + id + ", qty=" + qty + "]";
        }
    }

    /** Bounded type variable: T extends BaseOrder erases to a concrete raw class. */
    public static class BoundedBase<T extends BaseOrder> {
        public T item;
    }

    public static class SpecialOrder extends BaseOrder {
        public SpecialOrder() {}
        public SpecialOrder(String id, int qty) {
            super(id, qty);
        }
    }

    public static class SpecialHolder extends BoundedBase<SpecialOrder> {
        public String tag;
    }

    @Test
    void boundedTypeVariablesBindThroughTheReflectionPath() {
        // The bounded T erases to Order.class — direct-read paths would
        // bind it as a plain Order (or via schema eligibility) and drop the
        // SpecialOrder argument; both must decline the field so the
        // ClassMapping + TypeBindings path serves it.
        SpecialHolder holder = mapper.fromJson(
                "{\"item\":{\"id\":\"s1\",\"qty\":7},\"tag\":\"t\"}",
                SpecialHolder.class);
        assertEquals("t", holder.tag);
        assertEquals(SpecialOrder.class, holder.item.getClass());
        assertEquals(new SpecialOrder("s1", 7), holder.item);
        // And the schema declines the bean for direct readers.
        BindingSchema schema = mapper.bindingSchemaFor(SpecialHolder.class);
        assertFalse(schema.eligibleForDirectReader(),
                "bounded type-variable fields must not take the direct-reader path");
    }

    /** Any-setter with the owner's variable: put(String k, T v). */
    public static class AnySetterPojo<T> {
        public java.util.Map<String, Object> captured = new java.util.LinkedHashMap<>();

        @io.hyperfoil.tools.jjq.mapper.JqAnySetter
        public void put(String key, T value) {
            captured.put(key, value);
        }
    }

    @Test
    void typedAnySetterBindsResolvedValues() {
        AnySetterPojo<BaseOrder> pojo = mapper.fromJson(
                "{\"extra\":{\"id\":\"o1\",\"qty\":8}}",
                new TypeToken<AnySetterPojo<BaseOrder>>() {}.getType());
        // The T-typed setter erases to Object.class — without resolving
        // before the fast path, the unknown key would bind a structural map.
        BaseOrder extra = (BaseOrder) pojo.captured.get("extra");
        assertEquals(new BaseOrder("o1", 8), extra);
    }

    /** Bounded any-setter variable: put(String k, T v) with T extends Order. */
    public static class BoundedAnySetterPojo<T extends BaseOrder> {
        public java.util.Map<String, Object> captured = new java.util.LinkedHashMap<>();

        @io.hyperfoil.tools.jjq.mapper.JqAnySetter
        public void put(String key, T value) {
            captured.put(key, value);
        }
    }

    @Test
    void boundedAnySetterBindsResolvedValues() {
        BoundedAnySetterPojo<SpecialOrder> pojo = mapper.fromJson(
                "{\"zz\":{\"id\":\"s2\",\"qty\":9}}",
                new TypeToken<BoundedAnySetterPojo<SpecialOrder>>() {}.getType());
        Object value = pojo.captured.get("zz");
        assertEquals(SpecialOrder.class, value.getClass());
        assertEquals(new SpecialOrder("s2", 9), value);
    }

    /** Lower-bounded wildcard raw-class consistency (nit parity with extractTypeArgument). */
    @Test
    void lowerBoundedWildcardErasesToItsBound() {
        // List<? super Order> elements bind as Order for deserialization.
        record SuperPage(List<? super Order> items) {}
        SuperPage page = mapper.fromJson(
                "{\"items\":[{\"id\":\"o1\",\"qty\":2}]}",
                new TypeToken<SuperPage>() {}.getType());
        assertEquals(new Order("o1", 2), page.items().get(0));
    }
}
