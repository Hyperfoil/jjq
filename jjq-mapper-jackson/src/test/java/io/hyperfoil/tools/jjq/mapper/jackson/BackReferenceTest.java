package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonManagedReference;
import com.fasterxml.jackson.annotation.JsonRawValue;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * @JsonManagedReference/@JsonBackReference for bidirectional parent-child
 * graphs (issue #291): the back-pointer never serializes (infinite
 * recursion guard); on deserialization, the enclosing parent is
 * auto-linked into the child's back-ref field. @JsonRawValue emits
 * raw JSON from a string field.
 */
class BackReferenceTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    // ---- parent-child: Order ↔ OrderLine ----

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
        @SuppressWarnings("unused")
        private void setOrder(Order order) { this.order = order; }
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
        // Build a live parent-child graph
        Order order = new Order();
        OrderLine line = new OrderLine();
        line.setSku("CPU-001");
        line.setQuantity(2);
        line.order = order; // simulate the back-reference
        order.setLines(List.of(line));

        // Serialize: the back-ref (order) never appears
        String json = mapper.toJson(order);
        assertEquals("{\"lines\":[{\"sku\":\"CPU-001\",\"quantity\":2}]}", json);

        // Deserialize: the back-ref is auto-linked from the enclosing parent
        Order restored = mapper.fromJson(json, Order.class);
        assertEquals(1, restored.getLines().size());
        assertEquals("CPU-001", restored.getLines().get(0).getSku());
        OrderLine restoredLine = restored.getLines().get(0);
        // The back-reference is the enclosing Order instance
        assertTrue(restored == restoredLine.getOrder(),
                "back-ref must link to the enclosing Order");
    }

    @Test
    void deepNestingLinksNearestParent() {
        Order order = new Order();
        OrderLine l1 = new OrderLine();
        l1.setSku("A");
        OrderLine l2 = new OrderLine();
        l2.setSku("B");
        order.setLines(List.of(l1, l2));

        String json = mapper.toJson(order);

        Order restored = mapper.fromJson(json, Order.class);
        for (OrderLine line : restored.getLines()) {
            assertTrue(restored == line.getOrder(),
                    "every child links to the enclosing parent");
        }
    }

    // ---- top-level child without a parent: no back-ref, no crash ----

    @Test
    void topLevelChildHasNullBackRef() {
        OrderLine standalone = mapper.fromJson(
                "{\"sku\":\"X\",\"quantity\":1}", OrderLine.class);
        assertEquals("X", standalone.getSku());
        assertEquals(1, standalone.getQuantity());
        assertEquals(null, standalone.getOrder()); // no enclosing parent
    }
}
