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
  <version>0.3.1-SNAPSHOT</version>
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

## Official TCK

The module runs `jakarta.json.bind:jakarta.json.bind-tck:3.0.4` directly via
Surefire `dependenciesToScan`:

```bash
mvn -pl jjq-jsonb test
```

Current result: **292 tests run, 0 failures, 0 errors, 6 skipped** (the six
skips are TCK `@Disabled` cases for upstream JSON-B API issues). The TCK's
four CDI/EE integration tests (two `cdi.customizedmapping` tests using a
CDI SE container) and the signature test are excluded from the standalone
runner (`**/cdi/**`, `**/signaturetest/**`) because they require a CDI
container rather than a plain JSON-B provider. CDI component creation is
covered by the `jjq-quarkus` integration (`JjqJsonbComponentCreator` wired
to ArC) and its deployment tests.

## Quarkus drop-in

`jjq-quarkus` includes this provider and registers a CDI `Jsonb` producer
that overrides Quarkus's default Yasson producer when the JSON-B capability
is present, honoring `io.quarkus.jsonb.JsonbConfigCustomizer` beans and
resolving adapters/serializers/deserializers through ArC.
