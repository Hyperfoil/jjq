package io.hyperfoil.tools.jjq.quarkus.deployment;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.Components;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.media.Discriminator;
import org.eclipse.microprofile.openapi.models.media.Schema;
import org.eclipse.microprofile.openapi.models.media.Schema.SchemaType;

/**
 * SmallRye OpenAPI schema patcher for jjq-native annotations (issue #299).
 *
 * <p>SmallRye reads Jackson/JSON-B annotations and MicroProfile
 * {@code @Schema}, but not {@code @JqName}, {@code @JqIgnore},
 * {@code @JqRequired}, {@code @JqNaming}, or the native polymorphic
 * families. The {@link JjqProcessor} builds the {@link Type} metadata from
 * Jandex and registers this filter only when {@code quarkus-smallrye-openapi}
 * is present.</p>
 *
 * <p>Build-time only: the filter is never loaded at application runtime.</p>
 */
final class JjqOpenApiFilter implements OASFilter {

    /** One property patch, keyed by its original Java field name. */
    record Property(String name, boolean ignored, String type, String itemType) {
    }

    /** Native polymorphic family metadata. */
    record Poly(String discriminator, Map<String, String> mapping,
            List<String> subtypes) {
    }

    /** Patch for one component schema. */
    record Type(String schemaName, Map<String, Property> properties,
            List<String> required, Poly poly) {
    }

    private final Map<String, Type> types;

    /**
     * Creates a filter from build-time metadata.
     *
     * @param types schema patches keyed by Java class name
     */
    JjqOpenApiFilter(Map<String, Type> types) {
        this.types = Map.copyOf(types);
    }

    @Override
    public void filterOpenAPI(OpenAPI openAPI) {
        Components components = openAPI.getComponents();
        if (components == null || components.getSchemas() == null) {
            return;
        }
        Map<String, Schema> schemas = new LinkedHashMap<>(components.getSchemas());
        Map<String, Type> bySchema = new LinkedHashMap<>();
        for (Type type : types.values()) {
            bySchema.put(type.schemaName(), type);
        }
        // Ensure poly subtype refs never dangle: SmallRye only scans types
        // referenced by an endpoint, not every permitted subtype. Families
        // absent from the document stay internal: their subtypes must not
        // leak into /q/openapi. Nested families expand transitively once a
        // synthesized subtype is itself a polymorphic base.
        Set<String> synthesized = new LinkedHashSet<>();
        Set<String> visitedPoly = new LinkedHashSet<>();
        Deque<Type> pending = new ArrayDeque<>();
        for (Type type : types.values()) {
            if (type.poly() != null && schemas.containsKey(type.schemaName())
                    && visitedPoly.add(type.schemaName())) {
                pending.add(type);
            }
        }
        while (!pending.isEmpty()) {
            Type base = pending.remove();
            for (String subtype : base.poly().subtypes()) {
                Type subtypeType = bySchema.get(subtype);
                if (!schemas.containsKey(subtype)) {
                    schemas.put(subtype, subtypeType != null ? createSchema(subtypeType)
                            : OASFactory.createSchema().addType(SchemaType.OBJECT));
                    synthesized.add(subtype);
                }
                if (subtypeType != null && subtypeType.poly() != null
                        && visitedPoly.add(subtype)) {
                    pending.add(subtypeType);
                }
            }
        }
        components.setSchemas(schemas);
        for (Type type : types.values()) {
            Schema schema = schemas.get(type.schemaName());
            if (schema == null) {
                continue;
            }
            // createSchema already wrote final wire names and filtered
            // ignored properties; a second property/required pass would
            // treat wire names as field names.
            patch(type, schema, synthesized.contains(type.schemaName()));
        }
    }

    private static Schema createSchema(Type type) {
        Schema schema = OASFactory.createSchema().addType(SchemaType.OBJECT);
        Map<String, Schema> properties = new LinkedHashMap<>();
        Set<String> ignored = new LinkedHashSet<>();
        for (var entry : type.properties().entrySet()) {
            Property property = entry.getValue();
            if (property.ignored()) {
                ignored.add(property.name());
                continue;
            }
            Schema propertySchema = OASFactory.createSchema()
                    .addType(schemaType(property.type()));
            if (propertySchema.getType() != null
                    && propertySchema.getType().contains(SchemaType.ARRAY)
                    && property.itemType() != null) {
                propertySchema.setItems(OASFactory.createSchema()
                        .addType(schemaType(property.itemType())));
            }
            properties.put(property.name(), propertySchema);
        }
        schema.setProperties(properties);
        if (type.required() != null) {
            List<String> required = new ArrayList<>();
            for (String name : type.required()) {
                if (!ignored.contains(name) && !required.contains(name)) {
                    required.add(name);
                }
            }
            schema.setRequired(required.isEmpty() ? null : required);
        }
        return schema;
    }

    private static SchemaType schemaType(String type) {
        return switch (type == null ? "" : type) {
            case "boolean" -> SchemaType.BOOLEAN;
            case "integer" -> SchemaType.INTEGER;
            case "number" -> SchemaType.NUMBER;
            case "array" -> SchemaType.ARRAY;
            case "object" -> SchemaType.OBJECT;
            default -> SchemaType.STRING;
        };
    }

    private static void patch(Type type, Schema schema, boolean synthesized) {
        if (!synthesized) {
            patchPropertiesAndRequired(type, schema);
        }
        patchPoly(type, schema);
    }

    private static void patchPropertiesAndRequired(Type type, Schema schema) {
        Map<String, Schema> original = schema.getProperties();
        if (original != null && type.properties() != null) {
            // Rebuild rather than remove in place: unrenamed properties must
            // stay in the schema, and SmallRye exposes unmodifiable maps.
            Map<String, Schema> properties = new LinkedHashMap<>();
            for (var entry : original.entrySet()) {
                Property property = type.properties().get(entry.getKey());
                if (property == null) {
                    properties.put(entry.getKey(), entry.getValue());
                } else if (!property.ignored()) {
                    properties.put(property.name(), entry.getValue());
                }
            }
            schema.setProperties(properties);
        }
        if (type.required() != null) {
            List<String> requiredNames = schema.getRequired() == null
                    ? new ArrayList<>() : new ArrayList<>(schema.getRequired());
            Set<String> ignoredWireNames = new LinkedHashSet<>();
            for (var entry : type.properties().entrySet()) {
                Property property = entry.getValue();
                if (property.ignored()) {
                    ignoredWireNames.add(property.name());
                    requiredNames.remove(entry.getKey());
                } else if (!property.name().equals(entry.getKey())
                        && requiredNames.remove(entry.getKey())) {
                    requiredNames.add(property.name());
                }
            }
            for (String required : type.required()) {
                if (!ignoredWireNames.contains(required)
                        && !requiredNames.contains(required)) {
                    requiredNames.add(required);
                }
            }
            schema.setRequired(requiredNames.isEmpty() ? null
                    : new ArrayList<>(new LinkedHashSet<>(requiredNames)));
        }
    }

    private static void patchPoly(Type type, Schema schema) {
        if (type.poly() != null) {
            List<Schema> oneOf = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (String subtype : type.poly().subtypes()) {
                if (seen.add(subtype)) {
                    oneOf.add(OASFactory.createSchema()
                            .ref("#/components/schemas/" + subtype));
                }
            }
            if (!oneOf.isEmpty()) {
                schema.setOneOf(oneOf);
            }
            if (type.poly().discriminator() != null) {
                Discriminator discriminator = OASFactory.createDiscriminator()
                        .propertyName(type.poly().discriminator());
                Map<String, String> mapping = new LinkedHashMap<>();
                for (var entry : type.poly().mapping().entrySet()) {
                    mapping.put(entry.getKey(),
                            "#/components/schemas/" + entry.getValue());
                }
                discriminator.setMapping(mapping);
                schema.setDiscriminator(discriminator);
            }
        }
    }
}
