package io.hyperfoil.tools.jjq.quarkus.test;

import java.time.OffsetDateTime;

/** Timezone-default fixture: an epoch number binds at the mapper's zone. */
public record OffsetPojo(OffsetDateTime at) {
}
