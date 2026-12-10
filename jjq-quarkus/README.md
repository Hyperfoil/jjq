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
  a generated mapping keep the reflection fallback; bridges come only from
  explicit `jjq-mapper-jackson` / `jjq-mapper-jsonb` module dependencies.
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
| `quarkus.jjq.rest-replacement` | auto: `true` when jjq is the only JSON REST engine, `false` when a JSON-B REST extension is present | Serve plain, Jackson-annotated, and JSON-B-annotated REST models (server and client) without `@JqMapped`. Set `true`/`false` to override. |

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
- `quarkus-rest-jsonb` / `quarkus-resteasy-jsonb` is present →
  replacement defaults to **off**, so JSON-B keeps serving its models and
  adapters. Set `quarkus.jjq.rest-replacement=true` to opt in anyway.
- An explicit `true` or `false` always wins.

## Native-image reflection

Quarkus augmentation registers model metadata for native images without
manual `@RegisterForReflection`:

- `@JqMapped` types and the transitive closure reached from their members
  (fields, superclasses, creator and builder signatures).
- REST-replacement models discovered from server and client endpoints,
  including multipart `@RestForm` parts and nested `@BeanParam` beans.
- `@JqBuilder` builders, `@JqConverter` converters, `@JqAdapter` target
  types, and Jackson `@JsonDeserialize(builder = ...)` builders.
- Polymorphic family bases and their sealed or annotated subtypes.
- Hibernate `@JdbcTypeCode(SqlTypes.JSON / JSON_ARRAY)` field types.
- Enums that fall back to reflection-based handling.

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
