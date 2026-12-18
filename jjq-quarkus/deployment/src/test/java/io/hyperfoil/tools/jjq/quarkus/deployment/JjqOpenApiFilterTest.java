package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.Components;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.media.Schema;
import org.eclipse.microprofile.openapi.models.media.Schema.SchemaType;
import org.jboss.jandex.ArrayType;
import org.jboss.jandex.DotName;
import org.jboss.jandex.Index;
import org.jboss.jandex.ParameterizedType;
import org.jboss.jandex.PrimitiveType;
import org.jboss.jandex.Type;
import org.junit.jupiter.api.Test;

/** Unit-level checks for the build-time schema patches (#299). */
class JjqOpenApiFilterTest {

    @Test
    void unrenamedPropertiesSurviveAndRequiredFollowsRenames() {
        OpenAPI api = openApi();
        Schema doc = api.getComponents().getSchemas().get("Doc");
        doc.addProperty("keep", OASFactory.createSchema().addType(SchemaType.STRING));
        doc.addProperty("oldName", OASFactory.createSchema().addType(SchemaType.STRING));
        doc.addProperty("ignored", OASFactory.createSchema().addType(SchemaType.STRING));
        doc.addRequired("oldName");
        doc.addRequired("ignored");

        Map<String, JjqOpenApiFilter.Property> properties = new LinkedHashMap<>();
        properties.put("keep", new JjqOpenApiFilter.Property("keep", false, "string", null));
        properties.put("oldName", new JjqOpenApiFilter.Property("newName", false, "string", null));
        properties.put("ignored", new JjqOpenApiFilter.Property("ignored", true, "string", null));
        new JjqOpenApiFilter(Map.of("Doc", new JjqOpenApiFilter.Type("Doc",
                properties, List.of("keep"), null))).filterOpenAPI(api);

        assertEquals(2, doc.getProperties().size());
        assertTrue(doc.getProperties().containsKey("keep"));
        assertTrue(doc.getProperties().containsKey("newName"));
        assertFalse(doc.getProperties().containsKey("oldName"));
        assertFalse(doc.getProperties().containsKey("ignored"));
        assertEquals(Set.of("keep", "newName"), Set.copyOf(doc.getRequired()));
    }

    @Test
    void duplicateSubtypesCollapseAndMissingSchemasAreSynthesized() {
        OpenAPI api = openApi();
        // Two wire values may map to the same subtype; oneOf must not repeat
        // the ref. The subtype schemas are built from the property metadata.
        Map<String, JjqOpenApiFilter.Property> circleProperties = new LinkedHashMap<>();
        circleProperties.put("radius", new JjqOpenApiFilter.Property(
                "radius", false, "number", null));
        circleProperties.put("labels", new JjqOpenApiFilter.Property(
                "labels", false, "object", null));
        JjqOpenApiFilter.Type circleType = new JjqOpenApiFilter.Type(
                "Circle", circleProperties, List.of(), null);
        JjqOpenApiFilter.Type squareType = new JjqOpenApiFilter.Type("Square",
                Map.of("side", new JjqOpenApiFilter.Property(
                        "side", false, "number", null)),
                List.of(), null);
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("circle", "Circle");
        mapping.put("round", "Circle");
        mapping.put("square", "Square");
        JjqOpenApiFilter.Type shape = new JjqOpenApiFilter.Type("Shape", Map.of(),
                List.of(), new JjqOpenApiFilter.Poly("kind", mapping,
                        List.of("Circle", "Circle", "Square")));

        new JjqOpenApiFilter(Map.of("Shape", shape, "Circle", circleType,
                "Square", squareType)).filterOpenAPI(api);

        Schema shapeSchema = api.getComponents().getSchemas().get("Shape");
        assertEquals(2, shapeSchema.getOneOf().size());
        assertTrue(api.getComponents().getSchemas().containsKey("Circle"));
        assertTrue(api.getComponents().getSchemas().containsKey("Square"));
        Schema circleSchema = api.getComponents().getSchemas().get("Circle");
        assertEquals(List.of(SchemaType.NUMBER),
                circleSchema.getProperties().get("radius").getType());
        assertEquals(List.of(SchemaType.OBJECT),
                circleSchema.getProperties().get("labels").getType());
        assertEquals(List.of(SchemaType.NUMBER),
                api.getComponents().getSchemas().get("Square")
                        .getProperties().get("side").getType());
    }

    @Test
    void internalFamiliesDoNotLeakSubtypeSchemas() {
        OpenAPI api = openApi();
        JjqOpenApiFilter.Type internal = new JjqOpenApiFilter.Type("Internal",
                Map.of(), List.of(), new JjqOpenApiFilter.Poly("kind",
                        Map.of("circle", "Circle"), List.of("Circle")));

        new JjqOpenApiFilter(Map.of("Internal", internal)).filterOpenAPI(api);

        assertFalse(api.getComponents().getSchemas().containsKey("Internal"));
        assertFalse(api.getComponents().getSchemas().containsKey("Circle"));
    }

    @Test
    void nestedPolyFamiliesExpandFromAPresentBase() {
        OpenAPI api = openApi();
        api.getComponents().addSchema("Base",
                OASFactory.createSchema().addType(SchemaType.OBJECT));
        JjqOpenApiFilter.Type base = new JjqOpenApiFilter.Type("Base", Map.of(),
                List.of(), new JjqOpenApiFilter.Poly("kind", Map.of("middle", "Middle"),
                        List.of("Middle")));
        JjqOpenApiFilter.Type middle = new JjqOpenApiFilter.Type("Middle", Map.of(),
                List.of(), new JjqOpenApiFilter.Poly("kind", Map.of("leaf", "Leaf"),
                        List.of("Leaf")));

        new JjqOpenApiFilter(Map.of("Base", base, "Middle", middle)).filterOpenAPI(api);

        assertTrue(api.getComponents().getSchemas().containsKey("Middle"));
        assertTrue(api.getComponents().getSchemas().containsKey("Leaf"));
        assertEquals(1, api.getComponents().getSchemas().get("Middle").getOneOf().size());
    }

    @Test
    void synthesizedSubtypesAreNotPatchedTwice() {
        OpenAPI api = openApi();
        api.getComponents().addSchema("Family",
                OASFactory.createSchema().addType(SchemaType.OBJECT));
        JjqOpenApiFilter.Type family = new JjqOpenApiFilter.Type("Family", Map.of(),
                List.of(), new JjqOpenApiFilter.Poly("kind", Map.of("sub", "Sub"),
                        List.of("Sub")));
        // Overlapping Java/wire names expose a second rename pass: if the
        // synthesized schema were patched again, bar -> foo would run twice
        // and drop bar.
        Map<String, JjqOpenApiFilter.Property> subProperties = new LinkedHashMap<>();
        subProperties.put("bar", new JjqOpenApiFilter.Property("foo", false, "string", null));
        subProperties.put("baz", new JjqOpenApiFilter.Property("bar", false, "string", null));
        subProperties.put("drop", new JjqOpenApiFilter.Property("drop", true, "string", null));
        JjqOpenApiFilter.Type sub = new JjqOpenApiFilter.Type("Sub", subProperties,
                List.of(), null);

        new JjqOpenApiFilter(Map.of("Family", family, "Sub", sub)).filterOpenAPI(api);

        Schema subSchema = api.getComponents().getSchemas().get("Sub");
        assertEquals(Set.of("foo", "bar"), subSchema.getProperties().keySet());
    }

    @Test
    void emptyRequiredIsOmitted() {
        OpenAPI api = openApi();
        Schema doc = api.getComponents().getSchemas().get("Doc");
        new JjqOpenApiFilter(Map.of("Doc", new JjqOpenApiFilter.Type("Doc",
                properties("name", "name"), List.of(), null))).filterOpenAPI(api);
        assertNull(doc.getRequired());
    }

    @Test
    void openApiSchemaUnwrapsOptionalAtomicRefAndMapsByteCharArraysToString() throws Exception {
        Index empty = Index.of(new Class<?>[0]);
        Type stringType = Type.create(DotName.createSimple("java.lang.String"), Type.Kind.CLASS);
        Type intType = Type.create(DotName.createSimple("java.lang.Integer"), Type.Kind.CLASS);

        Type optString = ParameterizedType.create(
                DotName.createSimple("java.util.Optional"), new Type[]{stringType}, null);
        Type refInt = ParameterizedType.create(
                DotName.createSimple("java.util.concurrent.atomic.AtomicReference"), new Type[]{intType}, null);
        Type listOfString = ParameterizedType.create(
                DotName.createSimple("java.util.List"), new Type[]{stringType}, null);
        Type optListOfString = ParameterizedType.create(
                DotName.createSimple("java.util.Optional"), new Type[]{listOfString}, null);

        Type byteArray = ArrayType.create(PrimitiveType.BYTE, 1);
        Type charArray = ArrayType.create(PrimitiveType.CHAR, 1);
        Type intArray = ArrayType.create(PrimitiveType.INT, 1);
        Type byteMatrix = ArrayType.create(PrimitiveType.BYTE, 2);

        assertEquals("string", JjqProcessor.openApiSchemaType(optString, empty));
        assertEquals("integer", JjqProcessor.openApiSchemaType(refInt, empty));
        assertEquals("array", JjqProcessor.openApiSchemaType(optListOfString, empty));
        assertEquals("string", JjqProcessor.openApiItemType(optListOfString, empty));

        assertEquals("string", JjqProcessor.openApiSchemaType(byteArray, empty));
        assertNull(JjqProcessor.openApiItemType(byteArray, empty));
        assertEquals("string", JjqProcessor.openApiSchemaType(charArray, empty));
        assertNull(JjqProcessor.openApiItemType(charArray, empty));

        assertEquals("array", JjqProcessor.openApiSchemaType(intArray, empty));
        assertEquals("integer", JjqProcessor.openApiItemType(intArray, empty));
        assertEquals("array", JjqProcessor.openApiSchemaType(byteMatrix, empty));
    }

    private static Map<String, JjqOpenApiFilter.Property> properties(String... pairs) {
        Map<String, JjqOpenApiFilter.Property> properties = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            properties.put(pairs[i], new JjqOpenApiFilter.Property(
                    pairs[i + 1], false, "string", null));
        }
        return properties;
    }

    private static OpenAPI openApi() {
        Components components = OASFactory.createComponents();
        components.addSchema("Doc", OASFactory.createSchema().addType(SchemaType.OBJECT));
        components.addSchema("Shape", OASFactory.createSchema().addType(SchemaType.OBJECT));
        return OASFactory.createOpenAPI().components(components);
    }
}
