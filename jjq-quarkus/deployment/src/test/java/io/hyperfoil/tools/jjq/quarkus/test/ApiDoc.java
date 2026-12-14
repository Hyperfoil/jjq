package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.JqRequired;

/** OpenAPI fixture: native rename, ignore, required, and naming strategy (#299). */
@JqMapped
@JqNaming(JqNaming.Strategy.SNAKE_CASE)
public record ApiDoc(@JqName("display-name") String displayName,
        @JqIgnore @JqRequired String internal,
        @JqRequired int count,
        String plainField) {
}
