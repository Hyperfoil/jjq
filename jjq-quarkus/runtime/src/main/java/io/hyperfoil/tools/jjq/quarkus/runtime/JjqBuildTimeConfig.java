package io.hyperfoil.tools.jjq.quarkus.runtime;

import static io.quarkus.runtime.annotations.ConfigPhase.BUILD_AND_RUN_TIME_FIXED;

import java.util.Optional;

import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Build-time configuration for the {@code jjq-quarkus} extension.
 *
 * <p>Fixed at build time because the CDI mapper is constructed once during
 * static initialization; a runtime change could not take effect without a
 * rebuild (same constraint as {@code quarkus-jackson} mapper settings).</p>
 */
@ConfigRoot(phase = BUILD_AND_RUN_TIME_FIXED)
@ConfigMapping(prefix = "quarkus.jjq")
public interface JjqBuildTimeConfig {

    /**
     * Fail request binding on unrecognized JSON properties instead of
     * ignoring them (Jackson {@code FAIL_ON_UNKNOWN_PROPERTIES} parity).
     * Disabled by default: unknown keys are ignored for forward
     * compatibility. Applied once when the CDI mapper is created — zero
     * per-request cost.
     */
    @WithDefault("false")
    boolean failOnUnknownProperties();

    /**
     * Generate direct byte-to-record readers for eligible flat
     * {@code @JqMapped} request records (issue #170). Enabled by default:
     * readers decode canonical request bodies without a {@code JqValue}
     * tree (plus the #215 positional-dispatch hint and double/float
     * support), and inputs outside their canonical fast path fall back to
     * the strict parse-plus-map path, so enabling the flag never changes
     * accepted inputs or error behavior. Set {@code false} to generate no
     * reader classes at all and keep request handling exactly on the
     * strict parse-plus-map path.
     */
    @WithDefault("true")
    boolean directReaders();

    /**
     * Act as a drop-in JSON REST replacement (server and client) for plain,
     * Jackson-annotated, and JSON-B-annotated models without requiring
     * {@code @JqMapped} (issues #266, #282).
     *
     * <p>Enabled by default when jjq is the only JSON REST engine on the
     * classpath. When another JSON REST engine is present (in practice the
     * JSON-B variants; Jackson cannot coexist with this extension), the
     * default flips to {@code false} so that engine keeps serving its
     * models, and applications opt in explicitly. An explicit {@code true}
     * or {@code false} always wins.</p>
     *
     * <p>When enabled, REST readers and writers claim JSON model types
     * (excluding standard JAX-RS/JDK carriers, Vert.x JSON types, JSON-P
     * types, and {@code HttpProblem}), build-time discovery generates
     * direct readers for eligible server request and client response models
     * without {@code @JqMapped}, and discovered REST models are registered
     * for reflection.</p>
     */
    Optional<Boolean> restReplacement();
}
