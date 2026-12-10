package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonManagedReference;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Discrimination pin: @JsonIgnore on both accessors of a parent-typed
 * field inside a @JsonManagedReference parent does NOT trigger back-ref
 * linking — only resolveBackReferenceName (explicit @JsonBackReference)
 * activates the link, not skip flags.
 */
class LinkDiscriminationTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    public static class Parent {
        @JsonManagedReference
        private java.util.List<Child> items;

        public Parent() {}
        public java.util.List<Child> getItems() { return items; }
        public void setItems(java.util.List<Child> i) { this.items = i; }
    }

    public static class Child {
        private String text;
        private Parent parent;

        public Child() {}
        public String getText() { return text; }
        public void setText(String t) { this.text = t; }

        @JsonIgnore
        public Parent getParent() { return parent; }
        @JsonIgnore
        public void setParent(Parent parent) { this.parent = parent; }
    }

    @Test
    void jsonIgnoreDoesNotTriggerBackRefInsideManagedParent() {
        Parent p = mapper.fromJson(
                "{\"items\":[{\"text\":\"ok\"}]}", Parent.class);
        assertNotNull(p.getItems());
        assertEquals("ok", p.getItems().get(0).getText());
        assertNull(p.getItems().get(0).getParent());
    }

    public static class RealParent {
        @JsonManagedReference
        private java.util.List<RealChild> children;

        public RealParent() {}
        public java.util.List<RealChild> getChildren() { return children; }
        public void setChildren(java.util.List<RealChild> c) { this.children = c; }
    }

    public static class RealChild {
        private String id;

        @JsonBackReference
        private RealParent parent;

        public RealChild() {}
        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public RealParent getParent() { return parent; }
        public void setParent(RealParent p) { this.parent = p; }
    }

    @Test
    void explicitBackRefStillLinksInsideManagedParent() {
        RealParent p = mapper.fromJson(
                "{\"children\":[{\"id\":\"a\"}]}", RealParent.class);
        assertNotNull(p.getChildren().get(0).getParent());
        assertEquals(p, p.getChildren().get(0).getParent());
    }
}
