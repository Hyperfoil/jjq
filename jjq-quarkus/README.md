# jjq-quarkus

Quarkus extension wiring `jjq-mapper` and the `jjq-jakarta` providers into
a Quarkus application: Jandex discovery of `@JqMapped` types, a CDI-managed
`JqMapper` singleton with all generated mappings pre-registered (no
`Class.forName`, no runtime reflection on the default path), JAX-RS
provider registration for both REST stacks, and optional Hibernate
`FormatMapper` support for Jackson-free applications.

Migrating from Jackson or JSON-B? Start with
[Coming from Jackson/JSON-B](../docs/migration-jackson.md): the
dependency surgery, null-semantics deltas, and per-type checklist in
dependency order.

## What gets registered

- `@JqMapped` records/classes: their `_JqMapping` classes are instantiated
  with direct constructor calls in a generated CDI producer. Types without
  a generated mapping keep the reflection fallback; bridges come from
  explicit `jjq-mapper-jackson` / `jjq-mapper-jsonb` module dependencies,
  `ServiceLoader` registrations, and CDI beans implementing
  `AnnotationBridge`. When a custom bridge is present, static annotation
  bakes (generated mappings, enum bindings, polymorphic tables, direct
  readers) are skipped so the reflective path, which sees every bridge,
  owns wire semantics.
- Enums with `@JsonValue`/`@JsonCreator` (or native equivalents) get
  compiled `_EnumBinding` classes when expressible; anything else stays
  reflective.
- Polymorphic families (`@JqType`, `@JqKeys`) resolve during augmentation
  and bake their dispatch tables into the producer (sealed permits metadata
  does not survive into native images).
- `JqMappedMessageBodyReader/Writer`, `JqValueMessageBodyReader/Writer`,
  the `JqValue` param converter, and the `JqBadRequestException` mapper are
  registered for Quarkus REST (`quarkus-rest`); the stack shares the same
  injected mapper. `quarkus-jackson` on the classpath fails the build fast
  (the two JSON extensions are mutually exclusive). RESTEasy Classic
  (`quarkus-resteasy`) is not supported — use Quarkus REST.

## Configuration (`quarkus.jjq.*`, build time)

| Property | Default | Meaning |
|---|---|---|
| `quarkus.jjq.fail-on-unknown-properties` | `false` | Fail request binding on unrecognized JSON properties (Jackson `FAIL_ON_UNKNOWN_PROPERTIES` parity); otherwise unknown keys are ignored. |
| `quarkus.jjq.direct-readers` | `true` | Generate direct byte-to-record readers for eligible flat request records (see below) and consult them before the tree path. Set `false` to keep request handling exactly on the strict parse-plus-map path. |
| `quarkus.jjq.rest-replacement` | auto: `true` when jjq is the only JSON REST engine, `false` when a JSON-B REST server or client extension is present | Serve plain, Jackson-annotated, and JSON-B-annotated REST models (server and client) without `@JqMapped`. Set `true`/`false` to override. |
| `quarkus.jjq.serialization-inclusion` | `always` | `always`, `non-null`, `non-absent`, `non-empty`, or `non-default`: mapper-wide serialization inclusion for properties without an explicit annotation (Jackson `setSerializationInclusion`). |
| `quarkus.jjq.property-naming-strategy` | `identity` | `identity`, `snake-case`, `lower-camel-case`, `upper-camel-case`, `upper-snake-case`, `lower-case`, `kebab-case`, or `lower-dot-case`: mapper-wide property naming for types without an explicit annotation (Jackson `PropertyNamingStrategies`). |
| `quarkus.jjq.timezone` | unset (UTC) | Default zone for temporal binding without an explicit `@JqFormat` zone and for epoch-based `OffsetDateTime`/`ZonedDateTime` values. |
| `quarkus.jjq.write-dates-as-timestamps` | `false` | Serialize temporals as numeric timestamps / Jackson JSR-310 arrays instead of ISO-8601 strings (Jackson `WRITE_DATES_AS_TIMESTAMPS`). |
| `quarkus.jjq.pretty-print` | `false` | Indent serialized JSON documents (two spaces; no width knob). |
| `quarkus.jjq.accept-case-insensitive-enums` | `false` | Accept enum wire values and constant names in any case (Jackson `ACCEPT_CASE_INSENSITIVE_ENUMS`). |
| `quarkus.jjq.accept-case-insensitive-properties` | `false` | Match incoming JSON object keys case-insensitively against property names (Jackson `ACCEPT_CASE_INSENSITIVE_PROPERTIES`). |
| `quarkus.jjq.read-unknown-enum-values-as-null` | `false` | Bind unrecognized enum wire values to `null` instead of failing (Jackson `READ_UNKNOWN_ENUM_VALUES_AS_NULL`). |
| `quarkus.jjq.accept-single-value-as-array` | `false` | Coerce a single JSON value into a 1-element list/set/array when a collection or array is expected (Jackson `ACCEPT_SINGLE_VALUE_AS_ARRAY`). |
| `quarkus.jjq.order-map-entries-by-keys` | `false` | Sort `Map` entries by key during serialization (Jackson `ORDER_MAP_ENTRIES_BY_KEYS`). |
| `quarkus.jjq.sort-properties-alphabetically` | `false` | Sort POJO/record properties alphabetically by wire name during serialization (Jackson `SORT_PROPERTIES_ALPHABETICALLY`). |
| `quarkus.jjq.wrap-root-value` | `false` | Wrap top-level serialized JSON documents in a single-key object using `@JqName`/`@JsonRootName` or the simple class name (Jackson `WRAP_ROOT_VALUE`). |
| `quarkus.jjq.unwrap-root-value` | `false` | Unwrap a single-key root wrapper object on deserialization (Jackson `UNWRAP_ROOT_VALUE`). |
| `quarkus.jjq.fail-on-null-for-primitives` | `false` | Fail binding when JSON `null` targets a primitive property (Jackson `FAIL_ON_NULL_FOR_PRIMITIVES`). |
| `quarkus.jjq.fail-on-empty-beans` | `false` | Fail serialization for property-less beans (Jackson `FAIL_ON_EMPTY_BEANS`). |
| `quarkus.jjq.default-view-inclusion` | `true` | Include properties without `@JqView`/`@JsonView` when an endpoint activates a view (Jackson `DEFAULT_VIEW_INCLUSION`). |
| `quarkus.jjq.duplicate-key-policy` | `reject` | Strict REST duplicate-key handling: `reject` (default, keeps direct readers), `keep-last` (Jackson parity; disables the fast paths), or `trust-unique`. |
| `quarkus.jjq.hibernate.lazy-parse` | `false` | Parse loaded Hibernate `JqValue` columns lazily via `JqValues.parseDocument(...).toLazyJqValue()` across `@JqValueColumn`, `@JavaType(JqValueJavaType.class)`, and JSON `JqValue` columns (avoids eager tree allocation on untouched subtrees and hits zero-copy compact serialization on re-persist). |

## Customizing the mapper

The extension produces one `@Singleton` `JqMapper`. Applications can
customize it without replacing it by contributing a `JqMapperCustomizer`
CDI bean:

```java
@Singleton
public class PrettyMapper implements JqMapperCustomizer {
    @Override
    public void customize(JqMapper.Builder builder) {
        builder.prettyPrint(true);
    }

    @Override
    public int priority() {
        return 100;
    }
}
```

Customizers run once at startup in descending `priority()` order (higher
first), after the `quarkus.jjq.*` configuration has been applied, so a
customizer can override a configured value. They only apply to the
extension-provided mapper.

To take full ownership of the mapper, provide a producer instead; the
extension producer is a CDI `@Reserve` bean and backs off automatically:

```java
@Singleton
public class MyMapper {
    @Produces
    @Singleton
    JqMapper mapper() {
        return JqMapper.builder().build();
    }
}
```

Custom annotation bridges can be registered either as CDI beans
implementing `io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge`, or
through `META-INF/services/io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge`.
CDI-bean bridges are applied at runtime only; ServiceLoader bridges are
also discovered during augmentation. Because the annotation processor
cannot see custom bridges, registering a non-built-in bridge disables
generated mappings, compiled enum bindings, baked polymorphic tables and
direct readers; the reflective mapper (which consults every bridge) serves
those types. The wire format is unchanged, only the route.

## HTTP parity notes

- Endpoints without `@Produces` default to `application/json`, matching
  `quarkus-rest-jackson`.
- Providers claim `application/json`, `text/json`,
  `application/x-ndjson`, and `application/stream+json`; Quarkus REST also
  ungroups `+json` suffixes (`application/problem+json`,
  `application/vnd.*+json`).
- Server `Multi<T>` endpoints stream one JSON object per line for
  `application/x-ndjson` / `application/stream+json` (no array wrapping)
  and JSON event data for `text/event-stream`; client `Multi<T>` methods
  read line-delimited responses. Line-delimited items are always compact
  single lines, even when `quarkus.jjq.pretty-print=true`.
- Non-UTF-8 `charset=` request bodies are transcoded before strict
  parsing, and responses are encoded in the negotiated charset.
- An empty or JSON-`null` body binds `Optional.empty()` for
  `Optional<T>`/`OptionalInt`/`OptionalLong`/`OptionalDouble` targets; a
  primitive target is rejected with `400 Bad Request` instead of an
  unboxing `NullPointerException`.
- With `rest-replacement=false`, `@RegisterRestClient` response types
  (including `List<T>` and `Uni<T>`/`CompletionStage<T>` payloads) are
  scanned for build-time direct-reader generation.

## Per-endpoint and per-client customization

`jjq-quarkus` mirrors Quarkus REST Jackson's customization hooks with
`JqMapper`-typed equivalents:

```java
public final class SnakeWriter implements BiFunction<JqMapper, Type, JqMapper> {
    @Override
    public JqMapper apply(JqMapper mapper, Type type) {
        return mapper.toBuilder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .build();
    }
}

@GET
@CustomSerialization(SnakeWriter.class)
public MyBody body() { ... }
```

`@CustomSerialization` and `@CustomDeserialization` accept a public no-arg
`BiFunction<JqMapper, Type, JqMapper>` on a resource method or class; the
function receives the effective mapper after any `ContextResolver` lookup and
the endpoint's generic type. `JqMapper.toBuilder()` seeds a variant with the
application's converters, mix-ins, polymorphic families, generated mappings,
and configuration.

A standard `ContextResolver<JqMapper>` registered as a provider overrides the
mapper for the types and media types it returns; the portable `jjq-jakarta`
providers honor the same contract. On the client, annotate a static method of
the REST client interface with `@ClientObjectMapper`:

```java
@RegisterRestClient
public interface BillingClient {
    @ClientObjectMapper
    static JqMapper mapper(JqMapper defaultMapper) {
        return defaultMapper.toBuilder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .build();
    }
}
```

A client-specific mapper wins over a client-context `ContextResolver`, which
wins over the application mapper. Methods and classes may also carry
`@CustomSerialization` / `@CustomDeserialization`.

Both hooks are resolved through build-time generated direct calls: the
extension validates the annotated methods/functions and emits a registry bean
that invokes the static mapper or constructs the function without runtime
reflection or reflective-registration metadata. A REST client listener records
the concrete client interface, so a client that shares a base interface with
another client does not inherit that client's mapper.

Raw `JqValue` endpoints honor the same `ContextResolver<JqMapper>` and custom
annotations for their `pretty-print` and strict `parseOptions` settings.

### Role-guarded properties

`@SecureField(rolesAllowed = ...)` hides a record component, field, or getter
from responses unless the JAX-RS `SecurityContext` grants one of the roles:

```java
public record Account(String id,
        @SecureField(rolesAllowed = "admin") String billingEmail) {}
```

Filtering applies to nested beans and runs on serialization only; request
bodies still bind the property. An explicit `rolesAllowed = {}` fails closed
(no caller sees the property). `@DisableSecureSerialization` on a resource
method or class turns it off, and `@EnableSecureSerialization` on a method
overrides a class-level disable. The check uses
`SecurityContext.isUserInRole`, so it follows whatever authentication
mechanism (Quarkus Security, custom filters) populated the request. Generated
`@JqMapped` mappings emit role guards; types without `@SecureField` keep their
direct-to-bytes fast path.

## Views (`@JsonView` / `@JqView`)

Jackson `@JsonView` on record components, fields, accessors, creator
parameters and REST endpoint/body-parameter annotations is honored, as is
the native `@JqView`. A property participates when the active view is the
same class as, or a subtype of, one of its declared views; unannotated
properties follow `quarkus.jjq.default-view-inclusion` (default `true`).

```java
public interface Views {
    interface Public {}
    interface Internal extends Public {}
}

@JqMapped
record User(@JsonView(Views.Public.class) String name,
            @JsonView(Views.Internal.class) String email) {}

@GET
@Path("/users/{id}")
@JsonView(Views.Public.class)
User get() { ... }
```

Endpoint and body-parameter annotations are resolved once per Java method
and cached, so endpoints without views pay one map lookup and never enter
the view-filtered path. `@JqMapped` types use their generated mapping's
view guards when the processor emitted them; older generated classes, POJO
builders, and identity mappings fall back to the reflection mapping. Direct
byte readers stay bypassed under a view. The mapper API exposes
`withView(Class)`, `toJsonWithView`, `toJsonBytesWithView`,
`toJqValueWithView`, `fromJsonWithView`, and
`Builder.defaultViewInclusion(boolean)` for non-REST callers.

## REST replacement mode (default, auto-safe)

When `quarkus.jjq.rest-replacement` resolves to `true`, jjq's server and
client providers claim JSON model types without requiring `@JqMapped`:
records and POJOs, `List<T>`, `T[]`, `Map<String, T>`, and scalars, plus
build-time direct readers and native-image reflection registration for
discovered request and response models. `@JqMapped` types keep their
generated mapping and DirectReader fast path; replacement mode only adds
shapes that previously had no jjq provider.

Raw carriers stay excluded: `String`, `byte[]`, streams, `Response`,
`Uni`/`Multi`, Vert.x `JsonObject`/`JsonArray`/`Buffer`, JSON-P types,
`HttpProblem`, and `JqValue` (served by the dedicated providers).

The default is auto-safe:

- jjq is the only JSON REST engine (`quarkus-jackson` already fails the
  build fast) → replacement is **on**.
- `quarkus-rest-jsonb` / `quarkus-resteasy-jsonb` / `quarkus-rest-client-jsonb`
  is present → replacement defaults to **off**, so JSON-B keeps serving its
  models and adapters. Set `quarkus.jjq.rest-replacement=true` to opt in anyway.
- An explicit `true` or `false` always wins.

## JSON-B drop-in provider

`jjq-quarkus` bundles `jjq-jsonb`. When the application uses a JSON-B REST
extension (`quarkus-rest-jsonb` / `quarkus-resteasy-jsonb`, which provides
the `io.quarkus.jsonb` capability), the extension registers a non-default
`Jsonb` producer backed by `JjqJsonbProvider`, replacing Quarkus's default
Yasson producer. It delegates `JsonbConfig` creation to Quarkus's own
`@All List<JsonbConfigCustomizer>` producer (preserving `@Priority` ordering
and user `JsonbConfig` producers) and is itself annotated
`@Reserve @Priority(1)`, so an application-supplied `@Produces Jsonb` wins
without ambiguity.

When `quarkus-rest-jsonb` (server) or `quarkus-rest-client-jsonb` (client) is
present alongside Quarkus REST / REST Client, `jjq-quarkus` accelerates standard
JSON-B endpoints end-to-end without requiring `@JqMapped` or changes to JSON-B
models:

- **Direct Vert.x buffer REST & REST Client providers**:
  `JjqJsonbServerMessageBodyWriter` / `JjqJsonbClientMessageBodyWriter`
  (priority `Priorities.USER + 50`) serialize through jjq's pooled `ByteOutput`
  (on the server, straight into a pooled direct Netty `ByteBuf` with automatic
  `Content-Length`, no chunked framing, declared `genericType` support,
  negotiated response charset, compact NDJSON framing, and raw `String`
  pass-through), and `JjqJsonbServerMessageBodyReader` /
  `JjqJsonbClientMessageBodyReader` (priority `Priorities.USER - 50`) decode
  directly from raw bytes (on the server, zero-copy from Vert.x's heap request
  slice; empty/blank body → `null` or `Optional.empty()`, single-pass request
  charset decoding, malformed or depth->1000 JSON → HTTP `400 Bad Request` on
  server / `ProcessingException` on client, duplicate keys → JSON-B last-wins).
  All stay `builtin = true` (yielding to user `@Provider`s and to
  `JjqServerMessageBody*`/`JjqClientMessageBody*` for `@JqMapped` types) and
  fall back transparently when an application supplies a custom non-jjq `Jsonb`
  bean.
- **Build-time JSON-B bytecode generation**: `JsonbBytecodeGenerator`
  discovers REST JSON models via Jandex and emits zero-reflection
  `*_JjqJsonbMapping` classes (direct getter/field reads, packed key stores,
  flat-scalar cycle-tracking skip, `NON_NULL`/`@JsonbNillable`, `.0`
  float/double preservation) and `*_JsonbDirectReader` classes (including
  `List<T>`/`T[]` wrappers, JSON-B §3.7.1 setter-over-field precedence, and
  document-order POJO setter invocation), wired through a generated
  `JjqJsonbGeneratedRegistry` bean. Generated fast paths activate at runtime
  only when `JsonbConfig` retains default mapping semantics (allowing
  Quarkus's built-in Vert.x `JsonObject`/`JsonArray` and `HttpProblem`
  serializers/deserializers); any `JsonbConfigCustomizer` override
  (`withNullValues(true)`, custom naming, order, visibility, date/binary
  format, strict I-JSON, or custom adapters/serializers/deserializers)
  disables them cleanly with zero drift and logs a startup `WARN` naming the
  exact reason (otherwise `INFO` logs the active mapping/reader counts).

JSON-B components referenced by annotations (adapters, serializers,
deserializers, visibility strategies) are resolved through ArC so `@Inject`
fields work as in the JSON-B CDI integration tests; adapter/serializer/
deserializer interfaces are auto-scoped as singletons. Plain injected
dependencies are registered only when they are concrete classes with a
no-arg or `@Inject` constructor and are not supplied by a `@Produces`
method/field (interfaces and abstract types are skipped), while classes that
are not CDI beans fall back to reflective construction. The provider, the
`JjqJsonbComponentCreator` service, and discovered `quarkus-rest-jsonb` REST
models are registered for native image, while the CDI `JqMapper` bean and its
generated mappings/direct readers stay on their existing fast path for
`@JqMapped` types.

See [docs/benchmarks-superheroes.md](../docs/benchmarks-superheroes.md#24-quarkus-rest-json-b-quarkus-rest-jsonb--jjq-quarkus-vs-yasson--jackson-3)
for `quarkus-rest-jsonb` + `jjq-quarkus` vs Eclipse Yasson and Jackson 3
Superheroes HTTP results (`2.55×` Jackson 3 / `~2.9×` Yasson on `GET /api/heroes`).

## Capabilities and OpenAPI

The extension provides `io.quarkus.json`, `io.quarkus.rest.json`, and
`io.quarkus.resteasy.reactive.json`. Extensions that only need a JSON
provider can check `io.quarkus.json`; `quarkus-http-problem` 4.0.0 currently
checks `io.quarkus.jackson`/`io.quarkus.jsonb` specifically
([quarkiverse/quarkus-http-problem#718](https://github.com/quarkiverse/quarkus-http-problem/issues/718)),
so apps using `quarkus-http-problem` cannot drop JSON-B completely yet. As
interim options: keep `quarkus-rest-jsonb` in default drop-in mode, keep
`quarkus-rest-jsonb` and set `quarkus.jjq.rest-replacement=true` explicitly so
jjq's REST providers own application endpoints, or keep bare `quarkus-jsonb`
(without `quarkus-rest-jsonb`) so `rest-replacement` auto-enables and
`JqProblemWriter` renders `application/problem+json`.

When `quarkus-smallrye-openapi` is present, the extension registers a
SmallRye OpenAPI filter that applies native `@JqName`, `@JqIgnore`,
`@JqRequired`, `@JqNaming`, `@JqType`, and `@JqKeys` to generated schemas:
renames, exclusions, required properties, naming strategies,
`Optional<T>`/`AtomicReference<T>` unwrapping, `byte[]`/`char[]` `"string"`
mapping, and `oneOf`/discriminator mappings. Jackson/JSON-B annotations remain
SmallRye's responsibility.

## Ecosystem integrations

The extension plugs jjq into the Jackson-free parts of the Quarkus ecosystem:

- **Vert.x JSON** — `JsonObject.mapFrom(...)`, `JsonObject.mapTo(...)`,
  `Json.encode(...)`, and `Json.decodeValue(...)` use the CDI `JqMapper`
  (via a `JsonFactory` service ordered before Quarkus's Jackson factory).
  This applies to JVM mode: Quarkus 4.0.1's GraalVM substitution for
  `JsonFactory.load()` unconditionally returns the Jackson factory, so
  native images still need an upstream fix before the Vert.x codec is used.
- **Qute** — a `ValueResolver` lets templates navigate native values
  without conversion: `{data.name}`, `{data.nested.count}`,
  `{data.items.get(0)}`, `{data.items.size}`, `{data.items.first}`,
  `{data.items.last}`, `{data.items.isEmpty}`, `{data.get('field')}`,
  and `{data.missing ?: 'fallback'}`. Object fields win over helper
  names; scalar values render as Java values (strings unquoted,
  `null`/`false`/`0` falsy in `{#if}` and fallbacks).
- **Build-time endpoint report & Dev UI** — when `quarkus-rest`
  (`Capability.REST`) is present, augmentation logs an `INFO` summary of
  JSON endpoint coverage in every build mode (test, dev, package, native).
  When `quarkus-rest-jsonb` is active with `rest-replacement=false`,
  non-`@JqMapped` endpoints are summarized as delegated to JSON-B (with
  per-endpoint details at `DEBUG`); when no other JSON REST engine is
  present and `rest-replacement=false`, declined endpoints log a `WARN` to
  catch RESTEasy's `toString()` fallback. Applications without
  `Capability.REST` stay intentionally silent. In dev mode, a Dev UI card
  exposes the same endpoint verdicts alongside mapped types, polymorphic
  families, direct readers, and active annotation bridges as build-time
  JSON data.

`quarkus-websockets-next`, `quarkus-redis-client`, and the Kafka/Messaging
extensions in Quarkus 4.0.1 hard-depend on `quarkus-jackson`, which
`jjq-quarkus` rejects. Those integrations need an upstream change (or a
deliberate relaxation of the Jackson exclusion) and are tracked separately.

## Hibernate JSON/XML columns

The extension registers a Hibernate `FormatMapper` for
`@JdbcTypeCode(SqlTypes.JSON / JSON_ARRAY)` columns. It always supports
`JqValue` and raw `String` columns. With `quarkus.jjq.rest-replacement=true`
it also accepts plain or Jackson/JSON-B-annotated records/POJOs, scalar and
nested collections, arrays, arbitrary maps, generic wrappers, UUIDs,
temporal values, and polymorphic families through the same mapper dispatch
as REST; strict `@JqMapped`-only behavior remains the default for direct
`JqValueFormatMapper` use.

When `jjq-xml` is an application dependency, the extension also registers
the `@XmlFormat` `JjqXmlFormatMapper`, supporting raw XML `String`/`JqValue`
columns and typed records through the XML tree projection. XML has no strict
`@JqMapped`-only scope, so this mapper always binds typed values regardless
of `quarkus.jjq.rest-replacement`; collections/arrays use a repeated
`<item>` wrapper. The XML projection represents empty elements as JSON
`null`, not `""`.

Hibernate 7/8's Oracle OSON streaming hooks (`readFromSource`/
`writeToTarget`) are Jackson parser/generator-specific; jjq deliberately
keeps the standard `CharSequence` path, matching Hibernate's JSON-B format
mapper.

## GraalVM Native Image optimizations

`jjq-quarkus` applies several native-image optimizations out of the box with no
extra `quarkus.native.additional-build-args` required:

- **Automatic `ByteOutput` SWAR adaptation and FFM pruning** — `ByteOutput`
  detects GraalVM Native Image via `org.graalvm.nativeimage.imagecode` and
  automatically switches clean-ASCII string scanning (`>= 32` chars) from FFM
  `MemorySegment` (which suffers Substrate VM AOT per-access check overhead) to
  a 4-char `char[]`-packed SWAR loop (20.6–30.2x faster on 128–2048 char
  strings in native images). Both Quarkus's default build-time class
  initialization (`RuntimeClassInitialization.initializeAtBuildTime("")`) and
  `jjq-core`'s bundled `META-INF/native-image/io.hyperfoil.tools/jjq-core/native-image.properties`
  constant-fold `IS_NATIVE_IMAGE` during analysis so GraalVM dead-code-eliminates
  `ByteOutput`'s FFM `MemorySegment` path automatically with zero warnings and
  no extra `quarkus.native.additional-build-args`. On JVM / GraalVM JIT, the
  FFM `MemorySegment` SWAR path stays active.
- **Build-time Gizmo 2 codegen and direct wiring** — `@JqMapped` `_JqMapping`
  classes are wired with direct constructor calls (no `Class.forName`), eligible
  REST request models get compiled `DirectReader`s, `quarkus-rest-jsonb` models
  get build-time `JjqJsonbGeneratedRegistry` mappings and direct readers, and
  eligible enums get compiled `_EnumBinding` classes.
- **Baked polymorphic dispatch tables** — `@JqType` and `@JqKeys` families
  resolve during augmentation and bake their subtype dispatch tables into the
  CDI producer because `Class.getPermittedSubclasses()` sealed metadata does not
  survive into native images.
- **Zero-`Unsafe` portable codecs & runtime-isolated hash seed** — `jjq-core`'s
  SWAR scanners and byte-direct number/UUID/temporal/Base64 codecs use standard
  `VarHandle` and `Math.multiplyHigh` intrinsics, optional `jjq-vector` SIMD
  kernels stay excluded and pruned from native builds cleanly, and
  `JjqProcessor` marks `io.hyperfoil.tools.jjq.value.JqValues$DupHashSeed` via
  `RuntimeInitializedClassBuildItem` (matching `jjq-core`'s
  `native-image.properties`) so duplicate-key hash randomization stays fresh
  per native process launch instead of freezing at build time.

## Native-image reflection

Quarkus augmentation registers model metadata for native images without
manual `@RegisterForReflection`, while skipping or narrowing classes served
entirely by zero-reflection generated code whenever no escape hatch (custom
`AnnotationBridge`, `JqMapperCustomizer`, custom `@Produces JqMapper`,
`quarkus-jsonb`, `@ClientObjectMapper`, `@CustomSerialization`/
`@CustomDeserialization`, or non-default mapper option) can disable fast paths:

- Verified `@JqMapped` records with loadable `*_JqMapping` classes, compiled
  `_EnumBinding` enums, and baked `@JqKeys` interfaces skip reflection
  completely (weak `*_JqMapping` constructor registration stays intact for
  `JqMapper.create()`).
- `@JqType`/`@JsonTypeInfo`/`@JsonbTypeInfo` interfaces narrow to class-level
  metadata only (0 methods/fields/constructors), plain unannotated enums narrow
  to `values()` only, and Hibernate `JqValue*` descriptors and JSON-B
  `ServiceLoader` providers narrow to constructors only.
- Unmapped nested types, mutable POJOs, REST-replacement models (including
  `@RestForm` / `@BeanParam` and `quarkus-rest-jsonb` REST models),
  `@JqBuilder`/`@JqConverter`/`@JqAdapter`/Jackson builder targets, Hibernate
  `@JdbcTypeCode(SqlTypes.JSON / JSON_ARRAY)` fields, and reflective enum
  fallbacks keep full reflection metadata automatically.

Classes from external, unindexed JARs are resolved through the deployment
classloader, so their superclasses, nested DTOs, record components, and
annotated subtypes are still traversed.

Two shapes cannot be inferred statically: DTOs passed to
`Response.ok(dto)` (or any dynamically built `Response` entity) and bodies
produced inside an `ExceptionMapper`. Register those with
`@RegisterForReflection` when they cross a REST boundary in a native
image. Client media types follow the MicroProfile REST Client spec:
`@Consumes` describes the outbound request body and `@Produces` the
inbound response.

## Direct readers (default on)

With `quarkus.jjq.direct-readers` enabled (the default), augmentation
compiles one reusable
reader per eligible request body type — flat `@JqMapped` records over
`String`, `int`, `long`, `double`, `float`, `boolean` and nullable boxed
equivalents with basic wire naming and required presence — from its
immutable binding
schema, and registers it on the CDI mapper. Request types are the record
types taken directly as `@POST`/`@PUT`/`@PATCH` parameters; one reader is
shared across endpoints, and serialization-only models get none.

At request time `fromJsonStrict` consults the reader first: canonical
requests decode straight from bytes with no `JqValue` tree, while unknown
or escaped names, nested values, accepted coercions, duplicates, and
malformed input fall back to the identical strict parse-plus-map path —
accepted inputs and error behavior never change, and user constructors run
only after the whole body has passed strict validation. Nested records
and collections, aliases, `@JqField` programs, custom converters,
creators, builders, polymorphic families, identity, any-setters, POJO
setters, and records wider than 64 fields keep the existing path.

Verify registration with `mapper.directReaderFor(MyRequest.class)` (null
means the existing path serves the type). Readers are stateless and shared
across requests; no per-request introspection, no document retention.
