package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonManagedReference;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Coverage pins for the reference-link review of #291: the #95.2 opt-in for
 * accessorless private back-refs, direct-reader disqualification through
 * {@code BindingSchema.compile}, mix-in-driven reference metadata, and
 * {@code BackReferenceContext.findCompatible}'s multi-level stack walk.
 */
class BackReferenceCoverageTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    // ---- #95.2 opt-in: private back-ref with NO getter and NO setter ----

    public static class PrivateChild {
        private String id;

        @JsonBackReference
        private PrivateParent parent;

        public PrivateChild() {}

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }

        // Test-only reader; not a JavaBean getter, so the field still has
        // no getter/setter method and must pass the gate via the annotation.
        PrivateParent backRef() { return parent; }
    }

    public static class PrivateParent {
        @JsonManagedReference
        private List<PrivateChild> children;

        public PrivateParent() {}

        public List<PrivateChild> getChildren() { return children; }
        public void setChildren(List<PrivateChild> children) { this.children = children; }
    }

    @Test
    void privateBackRefWithoutAccessorsOptsPastGateAndLinks() {
        PrivateParent parent = mapper.fromJson(
                "{\"children\":[{\"id\":\"p\"}]}", PrivateParent.class);
        assertEquals(1, parent.getChildren().size());
        assertEquals("p", parent.getChildren().get(0).getId());
        assertSame(parent, parent.getChildren().get(0).backRef(),
                "private @JsonBackReference without accessors must pass #95.2 and link");
    }

    // ---- BindingSchema.compile disqualifies both ends of a reference graph ----

    public static class SchemaChild {
        private String sku;

        @JsonBackReference
        private SchemaParent parent;

        public SchemaChild() {}

        public String getSku() { return sku; }
        public void setSku(String sku) { this.sku = sku; }
        public SchemaParent getParent() { return parent; }
        public void setParent(SchemaParent parent) { this.parent = parent; }
    }

    public static class SchemaParent {
        @JsonManagedReference
        private List<SchemaChild> children;

        public SchemaParent() {}

        public List<SchemaChild> getChildren() { return children; }
        public void setChildren(List<SchemaChild> children) { this.children = children; }
    }

    @Test
    void bindingSchemaDisqualifiesReferenceGraph() {
        // Generated direct readers never push BackReferenceContext: both the
        // pushing parent and the linking child must stay tree-path only.
        BindingSchema parent = mapper.bindingSchemaFor(SchemaParent.class);
        BindingSchema child = mapper.bindingSchemaFor(SchemaChild.class);
        assertFalse(parent.eligibleForDirectReader(),
                "managed-ref parent must not be direct-reader eligible: "
                        + parent.ineligibilityReasons());
        assertFalse(child.eligibleForDirectReader(),
                "back-ref child must not be direct-reader eligible: "
                        + child.ineligibilityReasons());
    }

    // ---- Multi-level nesting: findCompatible walks past intermediate frames ----

    public static class TreeNode {
        private String name;

        @JsonBackReference
        private TreeNode parent;

        @JsonManagedReference
        private List<TreeNode> children;

        public TreeNode() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public TreeNode getParent() { return parent; }
        public void setParent(TreeNode parent) { this.parent = parent; }
        public List<TreeNode> getChildren() { return children; }
        public void setChildren(List<TreeNode> children) { this.children = children; }
    }

    @Test
    void selfReferencingTreeLinksEveryLevel() {
        String json = "{\"name\":\"root\",\"children\":["
                + "{\"name\":\"a\",\"children\":[{\"name\":\"a1\"}]},"
                + "{\"name\":\"b\"}]}";
        TreeNode root = mapper.fromJson(json, TreeNode.class);
        TreeNode a = root.getChildren().get(0);
        TreeNode a1 = a.getChildren().get(0);
        TreeNode b = root.getChildren().get(1);
        assertNull(root.getParent());
        assertSame(root, a.getParent());
        assertSame(a, a1.getParent(), "grandchild links past the root frame");
        assertSame(root, b.getParent());
    }

    // ---- Mix-in-driven reference metadata (blocker 2) ----

    public static class MixInChild {
        private String id;
        private MixInParent parent;

        public MixInChild() {}

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public MixInParent getParent() { return parent; }
        public void setParent(MixInParent parent) { this.parent = parent; }
    }

    public static abstract class MixInChildAnnotations {
        @JsonBackReference
        private MixInParent parent;
    }

    public static class MixInParent {
        private List<MixInChild> children;

        public MixInParent() {}

        public List<MixInChild> getChildren() { return children; }
        public void setChildren(List<MixInChild> children) { this.children = children; }
    }

    public static abstract class MixInParentAnnotations {
        @JsonManagedReference
        private List<MixInChild> children;
    }

    @Test
    void mixInReferenceAnnotationsLink() {
        JqMapper mixInMapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(MixInChild.class, MixInChildAnnotations.class)
                .addMixIn(MixInParent.class, MixInParentAnnotations.class)
                .build();
        MixInParent parent = mixInMapper.fromJson(
                "{\"children\":[{\"id\":\"m\"}]}", MixInParent.class);
        assertEquals(1, parent.getChildren().size());
        assertSame(parent, parent.getChildren().get(0).getParent(),
                "mix-in @JsonManagedReference/@JsonBackReference must link");
        assertEquals("{\"children\":[{\"id\":\"m\"}]}", mixInMapper.toJson(parent),
                "mix-in @JsonBackReference must suppress serialization");
    }
}
