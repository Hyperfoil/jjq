package io.hyperfoil.tools.jjq.mapper.jackson;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JacksonPreReleaseFixesTest {

    private static JqMapper mapper() {
        return JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
    }

    @JsonInclude(JsonInclude.Include.NON_ABSENT)
    public record NonAbsentDto(
            String emptyStr,
            List<String> emptyList,
            Optional<String> missing,
            Optional<String> present,
            AtomicReference<String> emptyRef
    ) {}

    public static class GetterSetterPojo {
        private String first;
        private String last;

        @JsonGetter("first_name")
        public String readFirst() { return first; }

        @JsonSetter("first_name")
        public void assignFirst(String v) { this.first = v; }

        @JsonGetter("full_name")
        public String computeFullName() { return first + " " + last; }

        @JsonSetter("last_name")
        void assignLast(String v) { this.last = v; }
    }

    @JsonDeserialize(as = ConcretePet.class)
    public interface Pet {
        String name();
    }

    public record ConcretePet(String name) implements Pet {}

    public static class PetOwner {
        @JsonDeserialize(as = ConcretePet.class)
        public Pet favorite;
        @JsonDeserialize(as = LinkedList.class, contentAs = ConcretePet.class)
        public List<Pet> pets;
        @JsonDeserialize(contentAs = ConcretePet.class)
        public Map<String, Pet> byRole;
        @JsonDeserialize(contentAs = ConcretePet.class)
        public Pet[] petArray;
    }

    public static class AnyFieldPojo {
        public String id;
        @JsonAnySetter
        @JsonAnyGetter
        private Map<String, Object> extra;
    }

    public static class NonPublicAnyMethodsPojo {
        public String id;
        private final Map<String, String> attrs = new LinkedHashMap<>();

        @JsonAnySetter
        void putAttr(String k, String v) { attrs.put(k, v); }

        @JsonAnyGetter
        Map<String, String> attrs() { return attrs; }
    }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.NONE)
    public static class NoPublicFieldsPojo {
        public String hiddenPublic = "secret";
        private String visibleViaGetter = "ok";

        public String getVisibleViaGetter() { return visibleViaGetter; }
        public void setVisibleViaGetter(String v) { this.visibleViaGetter = v; }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Dog.class, name = "dog"),
            @JsonSubTypes.Type(value = Cat.class, name = "cat")
    })
    public interface Animal {}
    public interface Canine extends Animal {}
    public record Dog(String bark) implements Canine {}
    public record Cat(String meow) implements Animal {}

    @Test
    void annotationNamesIncludesJsonViewGetterAndSetter() {
        var names = new JacksonAnnotationBridge().annotationNames();
        assertTrue(names.contains("com.fasterxml.jackson.annotation.JsonView"));
        assertTrue(names.contains("com.fasterxml.jackson.annotation.JsonGetter"));
        assertTrue(names.contains("com.fasterxml.jackson.annotation.JsonSetter"));
    }

    @Test
    void nonAbsentMapsThroughJacksonBridge() {
        String json = mapper().toJson(new NonAbsentDto("", List.of(), Optional.empty(),
                Optional.of("x"), new AtomicReference<>(null)));
        var obj = JqValues.parse(json);
        assertTrue(obj.has("emptyStr"));
        assertTrue(obj.has("emptyList"));
        assertFalse(obj.has("missing"));
        assertEquals("x", obj.getField("present").stringValue());
        assertFalse(obj.has("emptyRef"));
    }

    @Test
    void jsonGetterAndJsonSetterSupportCustomAndComputedProperties() {
        JqMapper m = mapper();
        GetterSetterPojo pojo = m.fromJson("{\"first_name\":\"Ada\",\"last_name\":\"Lovelace\"}",
                GetterSetterPojo.class);
        assertEquals("Ada", pojo.readFirst());
        assertEquals("Ada Lovelace", pojo.computeFullName());

        String out = m.toJson(pojo);
        var parsed = JqValues.parse(out);
        assertEquals("Ada", parsed.getField("first_name").stringValue());
        assertEquals("Ada Lovelace", parsed.getField("full_name").stringValue());
    }

    @Test
    void jsonDeserializeAsAndContentAsWorkOnClassFieldCollectionMapAndArray() {
        JqMapper m = mapper();
        Pet top = m.fromJson("{\"name\":\"Rex\"}", Pet.class);
        assertEquals(new ConcretePet("Rex"), top);

        PetOwner owner = m.fromJson("""
                {
                  "favorite": {"name": "Bolt"},
                  "pets": [{"name": "A"}, {"name": "B"}],
                  "byRole": {"guard": {"name": "Max"}},
                  "petArray": [{"name": "Zoe"}]
                }""", PetOwner.class);
        assertEquals(new ConcretePet("Bolt"), owner.favorite);
        assertInstanceOf(LinkedList.class, owner.pets);
        assertEquals(List.of(new ConcretePet("A"), new ConcretePet("B")), owner.pets);
        assertEquals(Map.of("guard", new ConcretePet("Max")), owner.byRole);
        assertArrayEquals(new Pet[]{new ConcretePet("Zoe")}, owner.petArray);
    }

    @Test
    void anySetterMapFieldAndNonPublicAnyMethodsWork() {
        JqMapper m = mapper();
        AnyFieldPojo fieldPojo = m.fromJson("{\"id\":\"1\",\"k1\":\"v1\",\"k2\":42}", AnyFieldPojo.class);
        assertEquals("1", fieldPojo.id);
        assertNotNull(fieldPojo.extra);
        assertEquals("v1", fieldPojo.extra.get("k1"));
        assertEquals(42L, fieldPojo.extra.get("k2"));
        var emittedField = JqValues.parse(m.toJson(fieldPojo));
        assertEquals("1", emittedField.getField("id").stringValue());
        assertEquals("v1", emittedField.getField("k1").stringValue());
        assertFalse(emittedField.has("extra"));

        NonPublicAnyMethodsPojo methodPojo = m.fromJson(
                "{\"id\":\"2\",\"tag\":\"alpha\"}", NonPublicAnyMethodsPojo.class);
        assertEquals("2", methodPojo.id);
        assertEquals(Map.of("tag", "alpha"), methodPojo.attrs);
        var emittedMethod = JqValues.parse(m.toJson(methodPojo));
        assertEquals("alpha", emittedMethod.getField("tag").stringValue());
    }

    @Test
    void autoDetectFieldVisibilityNoneSuppressesPublicFields() {
        JqMapper m = mapper();
        NoPublicFieldsPojo p = new NoPublicFieldsPojo();
        var obj = JqValues.parse(m.toJson(p));
        assertFalse(obj.has("hiddenPublic"), "public field must be suppressed: " + obj.toJsonString());
        assertEquals("ok", obj.getField("visibleViaGetter").stringValue());

        NoPublicFieldsPojo parsed = m.fromJson(
                "{\"hiddenPublic\":\"hacked\",\"visibleViaGetter\":\"updated\"}", NoPublicFieldsPojo.class);
        assertEquals("secret", parsed.hiddenPublic, "public field must not be bound when fieldVisibility=NONE");
        assertEquals("updated", parsed.getVisibleViaGetter());
    }

    @Test
    void inheritedJsonTypeInfoResolvesSubInterfacePolymorphism() {
        JqMapper m = mapper();
        Canine canine = m.fromJson("{\"kind\":\"dog\",\"bark\":\"woof\"}", Canine.class);
        assertEquals(new Dog("woof"), canine);
        var serialized = JqValues.parse(m.toJson(canine));
        assertEquals("dog", serialized.getField("kind").stringValue());
        assertEquals("woof", serialized.getField("bark").stringValue());
        assertEquals(canine, m.fromJson(m.toJson(canine), Canine.class));
    }
}
