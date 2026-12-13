package io.hyperfoil.tools.jjq.quarkus.deployment;

import java.time.ZoneId;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.value.ParseOptions;

/**
 * Mapper settings baked into the generated CDI producer (issue #295).
 *
 * <p>Every value here maps 1:1 to a {@link io.hyperfoil.tools.jjq.mapper.JqMapper.Builder}
 * call. Defaults are the builder defaults, so an application that sets no
 * {@code quarkus.jjq.*} properties gets the same mapper as before.</p>
 *
 * @param failOnUnknownProperties    fail binding on unknown object keys
 * @param serializationInclusion     default serialization inclusion
 * @param propertyNamingStrategy     default property naming strategy
 * @param defaultTimeZone            default temporal zone, or {@code null} for UTC
 * @param writeDatesAsTimestamps     emit temporal values as timestamps
 * @param prettyPrint                indent serialized documents
 * @param acceptCaseInsensitiveEnums accept enum values in any case
 * @param failOnNullForPrimitives    fail when JSON null targets a primitive
 * @param failOnEmptyBeans           fail serializing property-less beans
 * @param generatedMappingsEnabled   use compile-time mappings/direct readers
 * @param defaultViewInclusion       include unannotated properties under a view
 * @param parseOptions               strict parse options (duplicate-key policy)
 */
record ProducerOptions(
        boolean failOnUnknownProperties,
        JqInclude.Include serializationInclusion,
        JqNaming.Strategy propertyNamingStrategy,
        ZoneId defaultTimeZone,
        boolean writeDatesAsTimestamps,
        boolean prettyPrint,
        boolean acceptCaseInsensitiveEnums,
        boolean failOnNullForPrimitives,
        boolean failOnEmptyBeans,
        boolean generatedMappingsEnabled,
        boolean defaultViewInclusion,
        ParseOptions parseOptions) {

    /**
     * Builder defaults with the given unknown-property policy, used by the
     * compatibility overloads and unit tests.
     *
     * @param failOnUnknownProperties fail binding on unknown object keys
     * @return options equivalent to an unconfigured mapper
     */
    static ProducerOptions defaults(boolean failOnUnknownProperties) {
        return new ProducerOptions(failOnUnknownProperties,
                JqInclude.Include.ALWAYS, JqNaming.Strategy.IDENTITY, null,
                false, false, false, false, false, true, true, ParseOptions.defaults());
    }

    /**
     * Copy with the generated-mappings/direct-reader flag changed.
     *
     * @param enabled whether compile-time bakes may be used
     * @return a copy with the requested flag
     */
    ProducerOptions withGeneratedMappingsEnabled(boolean enabled) {
        return new ProducerOptions(failOnUnknownProperties, serializationInclusion,
                propertyNamingStrategy, defaultTimeZone, writeDatesAsTimestamps,
                prettyPrint, acceptCaseInsensitiveEnums, failOnNullForPrimitives,
                failOnEmptyBeans, enabled, defaultViewInclusion, parseOptions);
    }

    /**
     * Whether any mapper-wide introspection default is non-default. Generated
     * mappings and direct readers bake annotation semantics at build time, so
     * they are skipped when these defaults are active (the runtime mapper
     * performs the same gate).
     *
     * @return true when naming, inclusion, or timezone defaults are overridden
     */
    boolean hasIntrospectionOverrides() {
        return serializationInclusion != JqInclude.Include.ALWAYS
                || propertyNamingStrategy != JqNaming.Strategy.IDENTITY
                || defaultTimeZone != null;
    }
}
