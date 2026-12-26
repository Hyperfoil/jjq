# jjq-jsonb

Jakarta JSON-B 3.0 provider backed by `jjq-mapper`. It implements
`jakarta.json.bind.spi.JsonbProvider` (registered through
`META-INF/services/jakarta.json.bind.spi.JsonbProvider`) and builds on
`JqMapper` + the JSON-B annotation bridge, with no Parsson or Yasson runtime
dependency. The only compile dependencies are the Jakarta JSON-B and JSON-P
APIs; a JSON-P provider is looked up only when JSON-P types are used.

## Usage

```xml
<dependency>
  <groupId>io.hyperfoil.tools</groupId>
  <artifactId>jjq-jsonb</artifactId>
  <version>${jjq.version}</version>
</dependency>
```

```java
Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
    .withNullValues(false)
    .withPropertyOrderStrategy(PropertyOrderStrategy.LEXICOGRAPHICAL));
String json = jsonb.toJson(record);
MyRecord value = jsonb.fromJson(json, MyRecord.class);
```

The provider honors JSON-B configuration defaults and options: null
omission, property order strategies, public field/accessor visibility,
built-in and custom naming strategies, formatting, locale/date formats,
binary strategies, strict I-JSON, creator parameter requirements, adapters,
serializers/deserializers, JSON-P values, legacy dates/calendars/time zones,
`java.time` types, optionals, and polymorphic `@JsonbTypeInfo` chains.

Serialization/deserialization stream and writer methods use direct UTF-8 byte
and `CharOutput` streaming paths (with the configured encoding cached at build
time), declared-type `toJson(object, runtimeType)` serialization restricts
output to the declared supertype, and parameterized adapters only match
compatible type arguments. Field-level and directional getter/setter
`@JsonbDateFormat` annotations (including `##time-in-millis` and custom locales)
are honored under default `JsonbConfig`. One-sided serializers/deserializers
fall back to standard mapping for the missing direction, and circular references
in objects and containers fail with `JsonbException`. For zero-copy HTTP
transports, `JjqJsonb` also exposes direct `ByteOutput` writing (`writeToBuffer`
with explicit charset and compact NDJSON overrides) and strict slice
deserialization (`fromJsonBytes` with explicit transport charset and a
`KEEP_LAST` fallback for duplicate JSON keys), and
`JjqJsonbBuilder.withGeneratedFastPaths(...)` accepts build-time generated
mappings and direct readers (activated only when `JsonbConfig` retains default
mapping semantics).

## Official TCK

The module runs **all 42 test classes** of `jakarta.json.bind:jakarta.json.bind-tck:3.0.4`
with zero exclusions:

- **Surefire (`mvn -pl jjq-jsonb test`)**: 39 core TCK classes + both CDI TCK
  classes (`AdaptersCustomizationCDITest`, `SerializersCustomizationCDITest`,
  backed by Weld SE in test scope) — **294 tests run, 288 passed, 6 skipped**
  (the six skips are upstream TCK `@Disabled` cases for Jakarta JSON-B API /
  Platform TCK issues `#180`, `#102`, `#103`, `#347`).
- **Failsafe (`mvn -pl jjq-jsonb verify`)**: runs `JSONBSigTest` against
  `jakarta.json.bind.sig_3.0.0` (both static and reflection modes for all six
  `jakarta.json.bind.*` API packages) — **1 test run, 1 passed**.

```bash
./mvnw -pl jjq-jsonb -am verify
```

Combined TCK result: **42 / 42 classes, 295 tests run, 0 failures, 0 errors,
6 upstream skips**. CI runs `./mvnw -B verify` on JDK 23 and JDK 25, so the
complete TCK executes automatically on every build.

Standard Jakarta CDI support (`CDI.current().getBeanManager()`, with
`CreationalContext` cleanup on `Jsonb.close()`) is loaded only when
`jakarta.enterprise.inject.spi.CDI` is present on the classpath, keeping
`jjq-jsonb` free of any runtime CDI dependency in standalone applications.

## Performance

### Standalone JMH (`JsonbProviderBenchmark`, JDK 25.0.4, `-prof gc`)

Apples-to-apples comparison on a 6-field POJO (`Payload`, with `double`,
`String`, `int`, `boolean`, `List<String>`) and a 50-element `List<Payload>`
with no code generation (ns/op and heap bytes/op, lower is better):

| Workload | `jjq-jsonb` | Jackson 3.2.3 | Eclipse Yasson 3 | vs Jackson 3 | vs Yasson 3 |
|---|---:|---:|---:|---:|---:|
| Single POJO — UTF-8 bytes/stream write | **191.8 ns** / 24 B | 239.3 ns / 768 B | 449.1 ns / 1,928 B | **1.25×** | **2.34×** |
| Single POJO — UTF-8 bytes/stream read | **239.9 ns** / 728 B | 351.5 ns / 1,232 B | 1,214.2 ns / 10,392 B | **1.47×** | **5.06×** |
| Single POJO — `String` write | **212.6 ns** / 200 B | 244.2 ns / 816 B | 353.8 ns / 1,280 B | **1.15×** | **1.66×** |
| Single POJO — `String` read | **242.2 ns** / 728 B | 485.2 ns / 1,136 B | 747.3 ns / 1,992 B | **2.00×** | **3.09×** |
| 50-element `List<Payload>` — bytes/stream write | **9,634 ns** / 1.2 KB | 10,169 ns / 19.0 KB | 17,574 ns / 29.8 KB | **1.06×** | **1.82×** |
| 50-element `List<Payload>` — bytes/stream read | **11,417 ns** / 30.8 KB | 15,127 ns / 22.7 KB | 32,982 ns / 93.2 KB | **1.32×** | **2.89×** |

### Quarkus 4 `rest-heroes` (`quarkus-rest-jsonb` + `jjq-quarkus`)

On Quarkus 4.0.1 `rest-heroes` (Temurin 27, 2 pinned cores, `MockHeroService`,
zero changes to standard JSON-B models), pairing `quarkus-rest-jsonb` with
`jjq-quarkus` (direct Netty `ByteBuf` + build-time Gizmo 2 codegen) reaches:

- **`GET /api/heroes` (81 KB / 100 heroes, max throughput):** **2.55× Jackson 3**
  (`37,094` vs `14,524 req/s`, **~2.9× Yasson**), within ~1.8% of native
  `jjq-quarkus` REST (`1.83×` Jackson 3 / `2.10×` Yasson even without the
  direct-buffer/codegen REST providers).
- **`PUT /api/heroes` (100 heroes + Bean Validation + MapStruct):** **+9.3%**
  over Jackson 3 (`14,935` vs `13,670 req/s`).
- **`POST /api/heroes` (single hero):** parity with Jackson 3 (`75,758` vs
  `75,538 req/s`).

See [docs/benchmarks-superheroes.md](../docs/benchmarks-superheroes.md#24-quarkus-rest-json-b-quarkus-rest-jsonb--jjq-quarkus-vs-yasson--jackson-3)
for full latency percentiles, pre-/post-codegen tables, and reproduction steps.

## Quarkus drop-in

`jjq-quarkus` includes this provider and registers a CDI `Jsonb` producer
that overrides Quarkus's default Yasson producer when the JSON-B capability
is present. It delegates `JsonbConfig` creation to Quarkus's ordered
`@All List<JsonbConfigCustomizer>` producer, lets application `Jsonb`/
`JsonbConfig` producers win (`@Reserve @Priority(1)`), resolves
adapters/serializers/deserializers through ArC, and releases dependent
component handles when `Jsonb.close()` runs.

When paired with `quarkus-rest-jsonb` or `quarkus-rest-client-jsonb`,
`jjq-quarkus` also registers direct buffer server/client providers
(`JjqJsonbServerMessageBodyWriter`/`Reader` and
`JjqJsonbClientMessageBodyWriter`/`Reader`) and emits build-time Gizmo 2
serialization mappings and direct readers for discovered REST server and client
models (automatically disabled at runtime if a `JsonbConfigCustomizer` changes
default mapping semantics such as `withNullValues(true)` or custom naming/order/
visibility/adapters). See
[jjq-quarkus/README.md](../jjq-quarkus/README.md#json-b-drop-in-provider)
for full details.
