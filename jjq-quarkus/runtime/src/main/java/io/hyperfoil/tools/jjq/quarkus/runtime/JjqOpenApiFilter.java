package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.Components;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.media.Discriminator;
import org.eclipse.microprofile.openapi.models.media.Schema;

/**
 * SmallRye OpenAPI schema patcher for jjq-native annotations (issue #299).
 * SmallRye reads Jackson/JSON-B annotations and MicroProfile {@code @Schema},
 * but not {@code @JqName}/{@code @JqIgnore}/{@code @JqRequired}/{@code @JqNaming}
 * or native polymorphic families. The extension builds the {@link Type}
 * metadata from Jandex and registers this filter only when
 * {@code quarkus-smallrye-openapi} is present.
 */
public final class JjqOpenApiFilter implements OASFilter {

    /** One property patch, keyed by its original Java field name. */
    public record Property(String name, boolean ignored) {
    }

    /** Native polymorphic family metadata. */
    public record Poly(String discriminator, Map<String, String> mapping,
            List<String> subtypes) {
    }

    /** Patch for one component schema. */
    public record Type(String schemaName, Map<String, Property> properties,
            List<String> required, Poly poly) {
    }

    private final Map<String, Type> types;

    /**
     * Creates a filter from build-time metadata.
     *
     * @param types schema patches keyed by Java class name
     */
    public JjqOpenApiFilter(Map<String, Type> types) {
        this.types = Map.copyOf(types);
    }

    @Override
    public void filterOpenAPI(OpenAPI openAPI) {
        Components components = openAPI.getComponents();
        if (components == null || components.getSchemas() == null) return;
        for (Type type : types.values()) {
            Schema schema = components.getSchemas().get(type.schemaName());
            if (schema == null) continue;
            patch(type, schema);
        }
    }

    private static void patch(Type type, Schema schema) {
        Map<String, Schema> original = schema.getProperties();
        if (original != null && type.properties() != null) {
            // SmallRye exposes unmodifiable model maps/lists; patch copies.
            Map<String, Schema> properties = new LinkedHashMap<>(original);
            for (var entry : type.properties().entrySet()) {
                Schema property = properties.remove(entry.getKey());
                if (entry.getValue().ignored() || property == null) continue;
                String wireName = entry.getValue().name();
                if (!wireName.equals(entry.getKey())) {
                    properties.put(wireName, property);
                }
            }
            schema.setProperties(properties);
        }
        if (type.required() != null) {
            List<String> requiredNames = schema.getRequired() == null
                    ? new ArrayList<>() : new ArrayList<>(schema.getRequired());
            if (type.properties() != null) {
                for (var entry : type.properties().entrySet()) {
                    if (entry.getValue().ignored()
                            || !entry.getValue().name().equals(entry.getKey())) {
                        requiredNames.remove(entry.getKey());
                    }
                }
            }
            for (String required : type.required()) {
                if (!requiredNames.contains(required)) {
                    requiredNames.add(required);
                }
            }
            schema.setRequired(requiredNames);
        }
        if (type.poly() != null) {
            List<Schema> oneOf = new ArrayList<>();
            for (String subtype : type.poly().subtypes()) {
                oneOf.add(OASFactory.createSchema()
                        .ref("#/components/schemas/" + subtype));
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
