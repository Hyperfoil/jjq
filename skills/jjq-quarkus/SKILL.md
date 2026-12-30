---
name: jjq-quarkus
description: >-
  Guides Quarkus 4 integration with jjq-quarkus and jjq-jakarta: replacing Jackson
  in Quarkus REST and REST Client, accelerating quarkus-rest-jsonb and
  quarkus-rest-client-jsonb as a drop-in JSON-B 3.0 provider with direct Vert.x
  buffers and build-time codegen, Hibernate ORM JSON/BYTEA/XML persistence,
  quarkus.jjq.* configuration, JqMapperCustomizer, @SecureField, @JsonView,
  OpenAPI, Qute, Vert.x, and GraalVM native-image support. Use when adding or
  configuring jjq in Quarkus or Jakarta EE applications.
license: Apache-2.0
metadata:
  author: Hyperfoil
  version: "0.3.1"
---

# jjq-quarkus — Quarkus 4 & Hibernate Integration

`io.hyperfoil.tools:jjq-quarkus` wires `jjq-mapper`, `jjq-jsonb`, and `jjq-jakarta` into Quarkus 4 with build-time Gizmo 2 codegen, direct Vert.x `ByteBuf` I/O, and automatic native-image reflection metadata.

## Choosing Your Quarkus 4 Mode

| Scenario | Dependencies | What Happens Automatically |
|---|---|---|
| **Jackson-free Quarkus REST / REST Client** (fastest, smallest footprint) | `quarkus-rest` (+ `quarkus-rest-client`) + `jjq-quarkus` (+ `jjq-mapper-processor` `provided`, optional `jjq-mapper-jackson`) | `quarkus.jjq.rest-replacement` auto-enables (`true`). Serves plain/Jackson/JSON-B/record models, builds direct readers, registers Vert.x `JsonCodec`, Qute resolver, OpenAPI filter, and Hibernate `FormatMapper`. Annotate hot DTOs with `@JqMapped`. |
| **Drop-in acceleration for `quarkus-rest-jsonb` / `quarkus-rest-client-jsonb`** | Keep `quarkus-rest-jsonb` / `quarkus-rest-client-jsonb`, add `jjq-quarkus` | Replaces Yasson with `jjq-jsonb` (42/42 TCK), honors `JsonbConfigCustomizer` and ArC `@Inject` adapters/serializers, registers direct Vert.x buffer server/client providers + build-time `JjqJsonbGeneratedRegistry`, and auto-sets `rest-replacement=false` so JSON-B owns non-`@JqMapped` models. |
| **Hibernate ORM raw JSON with zero copy** | `quarkus-hibernate-orm` + `jjq-quarkus` (or `jjq-jakarta`) | Use `@JqValueColumn` (or `@JqValueColumn(lazy = true)` for multi-MB documents) + `@Column(columnDefinition = "BYTEA")` on `JqValue` fields for binary JDBC I/O (`JqValueJdbcType`) with `Immutability` (skips dirty-check deep copies); or enable globally via `quarkus.jjq.hibernate.lazy-parse=true`. |
| **Hibernate ORM `@JdbcTypeCode(SqlTypes.JSON)`** | `quarkus-hibernate-orm` + `jjq-quarkus` | Auto-registers `JjqFormatMapper` (`JqValue`, raw `String`, plus records/POJOs/collections when `rest-replacement=true`). Add `jjq-xml` for `@XmlFormat` (`JjqXmlFormatMapper`). |
| **Non-Quarkus Jakarta EE / JAX-RS** | `jjq-jakarta` (not `jjq-quarkus`) | Portable `MessageBodyReader`/`Writer`, `ParamConverterProvider`, `JqBadRequestExceptionMapper`, JPA `JqValueConverter`. |

## Quick Setup Examples

### 1. Customize the CDI `JqMapper` (without replacing it)

```java
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import jakarta.inject.Singleton;

@Singleton
public class AppMapperCustomizer implements JqMapperCustomizer {
    @Override
    public void customize(JqMapper.Builder builder) {
        builder.prettyPrint(true);
    }

    @Override
    public int priority() {
        return 100; // higher runs first, after quarkus.jjq.* properties
    }
}
```

To replace `JqMapper` completely, declare a `@Produces @Singleton JqMapper` (the extension's producer is `@Reserve` and backs off automatically). Likewise, for JSON-B, application `@Produces Jsonb` / `@Produces JsonbConfig` beans win automatically (`@Reserve @Priority(1)`).

### 2. Role-Guarded Fields & Views

```java
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqView;
import io.hyperfoil.tools.jjq.quarkus.SecureField;

@JqMapped
public record Account(
        @JqView(Views.Public.class) String id,
        @SecureField(rolesAllowed = "admin") String billingEmail) {}
```

- `@SecureField` filters on serialization using `SecurityContext.isUserInRole`; toggle per endpoint/class with `@DisableSecureSerialization` / `@EnableSecureSerialization`.
- `@JqView` and Jackson `@JsonView` work on record components, fields, accessors, and JAX-RS endpoint methods/parameters.

### 3. Zero-Copy Hibernate `BYTEA` `JqValue` Column

```java
import io.hyperfoil.tools.jjq.jakarta.JqValueColumn;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.persistence.*;

@Entity
public class PayloadEntity {
    @Id public Long id;

    @JqValueColumn(lazy = true) // omit lazy = true for default eager parsing
    @Column(columnDefinition = "BYTEA")
    public JqValue data;
}
```

## GraalVM Native Image (Out of the Box)

`jjq-quarkus` requires no extra `quarkus.native.additional-build-args` for GraalVM Native Image optimization:
- **Automatic `ByteOutput` SWAR, build-time init & runtime-isolated hash seed:** `ByteOutput` automatically detects Native Image (`org.graalvm.nativeimage.imagecode`) and switches clean-ASCII string scanning (`>= 32` chars) from FFM `MemorySegment` to 4-char `char[]`-packed SWAR (20.6–30.2x faster on 128–2048 char strings in native images). Both Quarkus's default build-time class init and `jjq-core`'s bundled `META-INF/native-image/io.hyperfoil.tools/jjq-core/native-image.properties` constant-fold `IS_NATIVE_IMAGE`, `VarHandle`s, and absent `jjq-vector` SPIs automatically with zero warnings and no extra `quarkus.native.additional-build-args`, while `JjqProcessor` registers `JqValues$DupHashSeed` via `RuntimeInitializedClassBuildItem` so duplicate-key hash randomization stays fresh per native process launch. JVM / GraalVM JIT runs keep FFM SWAR enabled.
- **Build-time Gizmo 2 codegen & direct wiring:** Pre-registers `@JqMapped` `_JqMapping` constructors directly (no `Class.forName`), compiles `DirectReader` byte readers for eligible REST models, compiles `JjqJsonbGeneratedRegistry` mappings/readers for `quarkus-rest-jsonb`, compiles `_EnumBinding` classes, and bakes `@JqType`/`@JqKeys` polymorphic dispatch tables (since sealed `getPermittedSubclasses()` metadata does not survive into native images).
- **Trimmed automatic reflection metadata:** Registers discovered REST/REST Client (`@RestForm`, `@BeanParam`), JSON-B, polymorphic, builder/converter/adapter, mutable POJO, unmapped nested, and Hibernate JSON/JSON_ARRAY models (including unindexed external JARs), while skipping verified zero-reflection `@JqMapped` records, compiled `_EnumBinding` enums, and `@JqKeys` interfaces — and narrowing `@JqType` interfaces to class metadata only, plain enums to `values()`, and Hibernate/JSON-B provider classes to constructors only — whenever no runtime escape hatch can disable fast paths.

## Critical Pitfalls to Avoid

1. **Never mix `quarkus-jackson` (or `quarkus-rest-jackson`) with `jjq-quarkus`.** They are mutually exclusive and fail the build fast. Find transitive carriers with `mvn dependency:tree | grep -i jackson`. (Quarkus extensions that hard-depend on `quarkus-jackson` — e.g. `quarkus-websockets-next`, `quarkus-redis-client`, Kafka/Messaging in Quarkus 4.0.1 — cannot coexist yet. `quarkus-rest-jsonb` and `quarkus-rest-client-jsonb` *can* coexist and are accelerated.)
2. **RESTEasy Classic (`quarkus-resteasy`) is not supported.** Use Quarkus REST (`quarkus-rest`).
3. **Check `annotationProcessorPaths` in Maven.** If `maven-compiler-plugin` defines `<annotationProcessorPaths>`, explicitly add `jjq-mapper-processor`, or `@JqMapped` silently falls back to reflection (watch the build log for `generated mapping ... not found`).
4. **Dynamic `Response.ok(dto)` and `ExceptionMapper` bodies in native images.** Static endpoint discovery cannot infer runtime `Response` entity types — annotate those DTOs with `@RegisterForReflection` (or `@JqMapped`).
5. **Vert.x `JsonObject.mapFrom`/`mapTo` in native images.** Works in JVM mode via `JjqVertxJsonFactory`; in Quarkus 4.0.1 native images, Quarkus's own `JsonFactory.load()` substitution currently overrides service discovery.
6. **JSON-B fast-path fallback is automatic and safe.** Any `JsonbConfigCustomizer` that changes default mapping semantics (`withNullValues(true)`, custom naming/order/visibility/date/binary format, strict I-JSON, or custom adapters/serializers) cleanly disables build-time `JjqJsonbGeneratedRegistry` fast paths so behavior never drifts.
7. **Raw `JqValue` endpoint subtypes.** Declaring a parameter as `JqObject` or `JqArray` validates the incoming JSON shape strictly and returns HTTP `400 Bad Request` on mismatch (or `ProcessingException` on the client).
8. **`quarkus-http-problem` 4.0.0 capability check.** `ProblemProcessor` requires `io.quarkus.jackson` or `io.quarkus.jsonb` (does not accept `io.quarkus.json` yet; tracked in `quarkiverse/quarkus-http-problem#718`). Do **not** tell users with `quarkus-http-problem` to drop all JSON-B artifacts: keep `quarkus-rest-jsonb` (default JSON-B drop-in mode, or set `quarkus.jjq.rest-replacement=true` explicitly so jjq's own REST providers own app endpoints), or keep bare `quarkus-jsonb` so `rest-replacement` auto-enables and `JqProblemWriter` renders `application/problem+json`.

## Detailed Reference

For the complete `quarkus.jjq.*` build-time configuration table, per-endpoint/client customization (`@CustomSerialization`, `@ClientObjectMapper`), OpenAPI, Qute, Dev UI, and Hibernate XML mapper details, read [references/config-and-integrations.md](./references/config-and-integrations.md).
