# jjq-quarkus Configuration & Ecosystem Reference

## Build-Time Configuration (`quarkus.jjq.*`)

All properties are fixed at build time (`BUILD_AND_RUN_TIME_FIXED`) because the CDI `JqMapper` is built during static init.

| Property | Default | Effect |
|---|---|---|
| `quarkus.jjq.rest-replacement` | auto (`true` if jjq is sole JSON engine; `false` if `quarkus-rest-jsonb` / `quarkus-rest-client-jsonb` present) | Serve plain, Jackson-annotated, and JSON-B-annotated REST server/client models without `@JqMapped`. Explicit `true`/`false` always wins. |
| `quarkus.jjq.direct-readers` | `true` | Generate build-time direct byte-to-record/POJO readers for eligible REST models. |
| `quarkus.jjq.fail-on-unknown-properties` | `false` | Fail request binding on unknown JSON keys. |
| `quarkus.jjq.serialization-inclusion` | `always` | `always`, `non-null`, `non-absent`, `non-empty`, or `non-default`. |
| `quarkus.jjq.property-naming-strategy` | `identity` | `identity`, `snake-case`, `lower-camel-case`, `upper-camel-case`, `upper-snake-case`, `lower-case`, `kebab-case`, `lower-dot-case`. |
| `quarkus.jjq.timezone` | unset (UTC) | Default `ZoneId` for temporals without `@JqFormat` zone and epoch-based offsets. |
| `quarkus.jjq.write-dates-as-timestamps` | `false` | Serialize temporals as numeric timestamps / JSR-310 arrays. |
| `quarkus.jjq.pretty-print` | `false` | 2-space pretty-printed JSON (automatically suppressed on `application/x-ndjson` and `application/stream+json`). |
| `quarkus.jjq.accept-case-insensitive-enums` | `false` | Match enum wire values and constant names case-insensitively. |
| `quarkus.jjq.accept-case-insensitive-properties` | `false` | Match incoming JSON object keys case-insensitively. |
| `quarkus.jjq.read-unknown-enum-values-as-null` | `false` | Bind unknown enum wire values to `null` instead of failing. |
| `quarkus.jjq.accept-single-value-as-array` | `false` | Coerce a single JSON value into a 1-element collection/array. |
| `quarkus.jjq.order-map-entries-by-keys` | `false` | Sort `Map` entries lexicographically by key during serialization. |
| `quarkus.jjq.sort-properties-alphabetically` | `false` | Sort bean/record properties alphabetically by wire name unless explicitly ordered. |
| `quarkus.jjq.wrap-root-value` | `false` | Wrap top-level serialized documents in `{"RootName": ...}` (`@JqRootName`/`@JsonRootName`/simple name). |
| `quarkus.jjq.unwrap-root-value` | `false` | Unwrap a single-key root envelope on deserialization. |
| `quarkus.jjq.fail-on-null-for-primitives` | `false` | Reject JSON `null` targeting a primitive property. |
| `quarkus.jjq.fail-on-empty-beans` | `false` | Fail serialization for beans with no properties. |
| `quarkus.jjq.default-view-inclusion` | `true` | Include properties without `@JqView`/`@JsonView` when a view is active. |
| `quarkus.jjq.duplicate-key-policy` | `reject` | `reject` (keeps direct readers), `keep-last` (Jackson parity; disables direct readers), or `trust-unique`. |
| `quarkus.jjq.hibernate.lazy-parse` | `false` | Parse loaded Hibernate `JqValue` columns lazily via `JqValues.parseDocument(...).toLazyJqValue()` across all `@JqValueColumn`, `@JavaType(JqValueJavaType.class)`, and JSON `JqValue` columns. |

## Per-Endpoint & Per-Client Customization

```java
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.quarkus.ClientObjectMapper;
import io.hyperfoil.tools.jjq.quarkus.CustomSerialization;
import java.lang.reflect.Type;
import java.util.function.BiFunction;

// Endpoint customization (@CustomSerialization / @CustomDeserialization)
public final class SnakeWriter implements BiFunction<JqMapper, Type, JqMapper> {
    @Override
    public JqMapper apply(JqMapper mapper, Type type) {
        return mapper.toBuilder().namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
    }
}

// REST client customization
@RegisterRestClient
public interface BillingClient {
    @ClientObjectMapper
    static JqMapper mapper(JqMapper defaultMapper) {
        return defaultMapper.toBuilder().namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
    }
}
```

Standard JAX-RS `ContextResolver<JqMapper>` providers are also honored (precedence on client: `@ClientObjectMapper` → `ContextResolver<JqMapper>` → CDI `JqMapper`, then `@CustomSerialization`/`@CustomDeserialization`).

## Media Types & Streaming

- Claimed media types: `application/json`, `text/json`, `application/x-ndjson`, `application/stream+json` (plus `+json` suffixes like `application/problem+json`).
- Endpoints without `@Produces` default to `application/json`.
- `Multi<T>` endpoints stream one compact JSON line per item for `application/x-ndjson`/`application/stream+json` (even when `pretty-print=true` or `JsonbConfig.withFormatting(true)`).
- Non-UTF-8 `charset=` request/response headers are honored on both `JqMapper` and `JjqJsonb` providers.
- Empty/whitespace bodies bind `Optional.empty()` for `Optional*` targets and `null` for reference targets (primitives fail with HTTP `400`).

## Ecosystem Integrations

- **SmallRye OpenAPI:** Patches native `@JqName`, `@JqIgnore`, `@JqRequired`, `@JqNaming`, `@JqType`, `@JqKeys`, unwraps `Optional<T>`/`AtomicReference<T>`, and maps `byte[]`/`char[]` to `"string"`.
- **Qute:** Registers `JqValueQuteResolver` for `{data.field}`, `{data.items.size}`, `{data.items.first}`, `{data.items.last}`, `{data.items.isEmpty}`, `{data.get('key')}`.
- **Hibernate XML:** Adding `jjq-xml` auto-registers `@XmlFormat` `JjqXmlFormatMapper`.
- **HTTP Problem:** `jjq-quarkus` registers `JqProblemWriter` (`application/problem+json`) whenever `quarkus-http-problem` is present without a server REST JSON engine (`quarkus-rest-jsonb`/`quarkus-rest-jackson`). Note that `quarkus-http-problem` 4.0.0 still checks `io.quarkus.jackson`/`io.quarkus.jsonb` at build time ([quarkiverse/quarkus-http-problem#718](https://github.com/quarkiverse/quarkus-http-problem/issues/718)), so until upstream accepts `io.quarkus.json`, apps using `quarkus-http-problem` must either keep `quarkus-rest-jsonb` (optionally setting `quarkus.jjq.rest-replacement=true` explicitly) or keep bare `quarkus-jsonb` (which lets `rest-replacement` auto-enable and `JqProblemWriter` run).
- **Dev UI:** Local dev mode exposes a `jjq` card summarizing mapped types, polymorphic families, direct readers, bridges, and endpoint verdicts (safe in non-REST apps too).
