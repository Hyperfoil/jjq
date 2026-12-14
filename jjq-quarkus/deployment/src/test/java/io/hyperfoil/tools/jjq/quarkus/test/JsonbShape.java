package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;

/** JSON-B polymorphic family fixture for build-time discovery. */
@JsonbTypeInfo(key = "kind", value = {
        @JsonbSubtype(alias = "circle", type = JsonbCircle.class),
        @JsonbSubtype(alias = "square", type = JsonbSquare.class)
})
public interface JsonbShape {}
