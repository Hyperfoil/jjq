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
transports, `JjqJsonb` also exposes direct `BytOutput` writing (`writeToBuffer`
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
