package io.hyperfoil.tools.jjq.mapper;

import java.time.ZoneId;

/**
 * Mapper-wide introspection defaults threaded into {@link ClassMapping}
 * construction (issue #294). Explicit annotations on the target class,
 * annotation bridges, and mix-ins take priority over these defaults.
 *
 * @param namingStrategy               mapper-wide naming strategy, or {@code null} for {@link JqNaming.Strategy#IDENTITY}
 * @param inclusion                    mapper-wide serialization inclusion, or {@code null} for {@link JqInclude.Include#ALWAYS}
 * @param sortPropertiesAlphabetically sort properties alphabetically when no explicit order opts out
 * @param defaultTimeZone              mapper-wide timezone fallback for {@code @JqFormat} / temporal binding, or {@code null} for UTC
 */
record MappingDefaults(
        JqNaming.Strategy namingStrategy,
        JqInclude.Include inclusion,
        boolean sortPropertiesAlphabetically,
        ZoneId defaultTimeZone) {

    static final MappingDefaults DEFAULTS = new MappingDefaults(null, null, false, null);

    boolean hasOverrides() {
        return namingStrategy != null
                || inclusion != null
                || sortPropertiesAlphabetically
                || defaultTimeZone != null;
    }

    JqNaming.Strategy effectiveNaming(JqNaming.Strategy declared) {
        if (declared != null) return declared;
        return namingStrategy != null ? namingStrategy : JqNaming.Strategy.IDENTITY;
    }

    JqInclude.Include effectiveInclusion(JqInclude.Include declared) {
        if (declared != null) return declared;
        return inclusion != null ? inclusion : JqInclude.Include.ALWAYS;
    }
}
