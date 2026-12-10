package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonManagedReference;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * @JsonManagedReference/@JsonBackReference for bidirectional parent-child
 * graphs (issue #291): explicit bridge detection (resolveBackReferenceName,
 * not skip-flag inference), type-checked assignment, conditional push
 * (managed-ref types only).
 */
class BackReferenceTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    public static class OrderLine {
        private String sku;
        private int quantity;

        @JsonBackReference
        private Order order;

        public OrderLine() {}

        public String getSku() { return sku; }
        public void setSku(String sku) { this.sku = sku; }
        public int getQuantity() { return quantity; }
        public void setQuantity(int quantity) { this.quantity = quantity; }
        public Order getOrder() { return order; }
        public void setOrder(Order order) { this.order = order; }
    }

    public static class Order {
        @JsonManagedReference
        private List<OrderLine> lines;

        public Order() {}

        public List<OrderLine> getLines() { return lines; }
        public void setLines(List<OrderLine> lines) { this.lines = lines; }
    }

    @Test
    void backReferenceSkipsSerAndLinksOnDeser() {
        Order order = new Order();
        OrderLine line = new OrderLine();
        line.setSku("CPU-001");
        line.setQuantity(2);
        line.setOrder(order);
        order.setLines(List.of(line));

        String json = mapper.toJson(order);
        assertEquals("{\"lines\":[{\"sku\":\"CPU-001\",\"quantity\":2}]}", json);

        Order restored = mapper.fromJson(json, Order.class);
        assertEquals(1, restored.getLines().size());
        assertTrue(restored == restored.getLines().get(0).getOrder(),
                "back-ref must link to the enclosing Order");
    }

    @Test
    void multipleChildrenAllLinkToParent() {
        String json = "{\"lines\":[{\"sku\":\"A\"},{\"sku\":\"B\"},{\"sku\":\"C\"}]}";
        Order restored = mapper.fromJson(json, Order.class);
        for (OrderLine line : restored.getLines()) {
            assertTrue(restored == line.getOrder());
        }
    }

    @Test
    void topLevelChildHasNullBackRef() {
        OrderLine standalone = mapper.fromJson(
                "{\"sku\":\"X\",\"quantity\":1}", OrderLine.class);
        assertEquals("X", standalone.getSku());
        assertNull(standalone.getOrder());
    }

    // ---- @JsonIgnore is not a back-ref: no parent linking (review, finding 1) ----

    public static class BothIgnored {
        private String name;
        @JsonIgnore
        private String ignored;

        public BothIgnored() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getIgnored() { return ignored; }
        public void setIgnored(String ignored) { this.ignored = ignored; }
    }

    public static class BothIgnoredWrapper {
        private BothIgnored inner;

        public BothIgnoredWrapper() {}

        public BothIgnored getInner() { return inner; }
        public void setInner(BothIgnored inner) { this.inner = inner; }
    }

    @Test
    void jsonIgnoreIsNotBackRef() {
        BothIgnoredWrapper w = mapper.fromJson(
                "{\"inner\":{\"name\":\"ok\"}}", BothIgnoredWrapper.class);
        assertEquals("ok", w.getInner().getName());
    }

    // ---- unrelated wrapper: type check prevents wrong link (review, finding 2) ----

    public static class UnrelatedWrapper {
        private OrderLine stray;

        public UnrelatedWrapper() {}

        public OrderLine getStray() { return stray; }
        public void setStray(OrderLine stray) { this.stray = stray; }
    }

    @Test
    void typeCheckPreventsWrongParentLink() {
        UnrelatedWrapper w = mapper.fromJson(
                "{\"stray\":{\"sku\":\"loose\"}}", UnrelatedWrapper.class);
        assertEquals("loose", w.getStray().getSku());
        assertNull(w.getStray().getOrder());
    }
}
