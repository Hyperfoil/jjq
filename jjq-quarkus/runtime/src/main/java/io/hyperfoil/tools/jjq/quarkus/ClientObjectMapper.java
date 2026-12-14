package io.hyperfoil.tools.jjq.quarkus;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Defines a per-client {@link io.hyperfoil.tools.jjq.mapper.JqMapper} for a
 * Quarkus REST Client interface (issue #296), mirroring Quarkus REST
 * Client Jackson's {@code @ClientObjectMapper}.
 *
 * <p>The annotation goes on a {@code static} method of the client interface.
 * The method must return a {@link io.hyperfoil.tools.jjq.mapper.JqMapper} and
 * may take the application-wide mapper as its single parameter:</p>
 *
 * <pre>{@code
 * @RegisterRestClient
 * public interface BillingClient {
 *     @ClientObjectMapper
 *     static JqMapper mapper(JqMapper defaultMapper) {
 *         return defaultMapper.toBuilder()
 *                 .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
 *                 .build();
 *     }
 * }
 * }</pre>
 *
 * <p>One instance is created per client interface and reused for every call.
 * The default mapper must not be modified; use
 * {@link io.hyperfoil.tools.jjq.mapper.JqMapper#toBuilder()} instead.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ClientObjectMapper {
}
