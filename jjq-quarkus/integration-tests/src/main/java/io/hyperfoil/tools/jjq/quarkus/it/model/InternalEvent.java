package io.hyperfoil.tools.jjq.quarkus.it.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import io.hyperfoil.tools.jjq.mapper.JqKey;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqType;

/**
 * Non-REST domain model exercised strictly through {@code @Inject JqMapper}
 * over {@code String} HTTP payloads so Quarkus REST's
 * {@code ReflectiveHierarchyBuildItem} never registers it. Pins that
 * reflection-trimmed {@code @JqMapped} records, compiled {@code _EnumBinding}
 * enums, plain enums ({@code values()} only), {@code @JqKeys} interfaces,
 * and {@code @JqType} interfaces work end-to-end in native images.
 */
@JqMapped
public record InternalEvent(
        String id,
        Priority priority,
        Kind kind,
        Payload payload,
        Tag tag) {

    /** Plain unannotated enum: only {@code values()} is registered. */
    public enum Priority {
        LOW, HIGH
    }

    /** Compiled {@code _EnumBinding} enum: zero reflection registration. */
    public enum Kind {
        ALERT, METRIC;

        @JsonValue
        public String toWire() {
            return switch (this) {
                case ALERT -> "alert";
                case METRIC -> "metric";
            };
        }

        @JsonCreator
        public static Kind fromWire(String wire) {
            return switch (wire) {
                case "alert" -> ALERT;
                case "metric" -> METRIC;
                default -> throw new IllegalArgumentException("Unknown kind: " + wire);
            };
        }
    }

    /** Baked {@code @JqKeys} interface: zero reflection registration. */
    @JqKeys({
            @JqKey(value = "message", type = AlertPayload.class),
            @JqKey(value = "value", type = MetricPayload.class)
    })
    public sealed interface Payload permits AlertPayload, MetricPayload {
    }

    @JqMapped
    public record AlertPayload(String message) implements Payload {
    }

    @JqMapped
    public record MetricPayload(double value) implements Payload {
    }

    /** Baked {@code @JqType} interface: class-level metadata only (no methods/fields/ctors). */
    @JqType
    public sealed interface Tag permits LabelTag {
    }

    @JqMapped
    public record LabelTag(String key, String val) implements Tag {
    }
}
