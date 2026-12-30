---
name: jjq-mapper
description: >-
  Guides Java JSON data binding with jjq-mapper, compile-time code generation
  (jjq-mapper-processor and @JqMapped), Jackson and JSON-B annotation bridges
  (jjq-mapper-jackson, jjq-mapper-jsonb), and the TCK-compliant Jakarta JSON-B 3.0
  provider (jjq-jsonb). Use when binding JSON to Java records/POJOs, configuring
  JqMapper, migrating Jackson or JSON-B DTOs, handling generics/polymorphism/views,
  or streaming NDJSON/arrays into Java objects.
license: Apache-2.0
metadata:
  author: Hyperfoil
  version: "0.3.1"
---

# jjq-mapper & jjq-jsonb — Java Data Binding

`jjq-mapper` binds JSON / `JqValue` / `JqDocument` to Java records and POJOs with zero third-party dependencies. `jjq-jsonb` layers a full Jakarta JSON-B 3.0 provider (42/42 TCK classes) on top of it.

## Choosing the Right Binding Strategy

| Scenario | Recommended Setup | Why |
|---|---|---|
| Fast records/POJOs with minimal boilerplate | `jjq-mapper` (`JqMapper.create()`) | Zero dependencies; reflection fast paths + direct streaming serialization. |
| **Hot-path DTOs / GraalVM native image** | Add `@JqMapped` + `jjq-mapper-processor` (`provided` scope) | Compile-time `*_JqMapping` classes: no runtime reflection/MethodHandles, direct byte/char serialization (~11–15x faster than Jackson on pre-parsed trees). |
| **Existing Jackson-annotated DTOs** (Jackson 2 or 3) | Add `jjq-mapper-jackson` | Auto-discovered via `ServiceLoader`; depends only on `jackson-annotations` (works with both Jackson 2.x and 3.x). |
| **Existing JSON-B-annotated DTOs** on `JqMapper` | Add `jjq-mapper-jsonb` | Auto-discovered via `ServiceLoader`; bridges JSON-B annotations into `JqMapper`. |
| **Standards-compliant Jakarta JSON-B 3.0** (`Jsonb` API, `JsonbConfig`, adapters, serializers, CDI) | `jjq-jsonb` | Drop-in `JsonbProvider` passing **42/42 official JSON-B 3.0.4 TCK classes** with no Yasson/Parsson runtime dependency and near-`JqMapper` speed. |
| Sparse projection from a huge JSON payload into a small record | `@JqField(".deep.path")` + `fromJson(bytes, Cls)` or `fromDocument(doc, Cls)` | Extracts only referenced paths directly from bytes/tape without building the full tree. |
| Huge NDJSON or top-level JSON array → Java objects in O(1) memory | `mapper.streamFromJsonStrict(in, Cls)` / `streamArrayFromJsonStrict(in, Cls)` | Lazy `Stream<T>` decoding one element at a time (use try-with-resources). |

## Core Usage Patterns

```java
import io.hyperfoil.tools.jjq.mapper.*;
import java.util.List;

// 1. Build once and share across threads (JqMapper is immutable & thread-safe)
JqMapper mapper = JqMapper.builder()
        .failOnUnknownProperties(false)
        .serializationInclusion(JqInclude.Include.NON_ABSENT) // omits null, empty Optional*, AtomicReference(null)
        .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
        .build();

// 2. Strict byte[] deserialization (ALWAYS use *Strict for HTTP/untrusted input)
User user = mapper.fromJsonStrict(utf8Bytes, User.class);

// 3. Generic types via TypeToken<T>
TypeToken<List<User>> USER_LIST = new TypeToken<>() {};
List<User> users = mapper.fromJsonStrict(utf8Bytes, USER_LIST);

// 4. Direct serialization (bypasses JqValue tree whenever possible)
byte[] jsonBytes = mapper.toJsonBytes(user);
mapper.writeJson(user, outputStream);
mapper.writeJson(users, USER_LIST.type(), writer); // declared-type Writer streaming

// 5. Streaming NDJSON or top-level JSON arrays in O(single-record) memory
try (var stream = mapper.streamFromJsonStrict(ndjsonInputStream, User.class)) {
    stream.forEach(this::handle);
}
try (var stream = mapper.streamArrayFromJsonStrict(arrayInputStream, User.class)) {
    stream.forEach(this::handle);
}
```

## Compile-Time Processor (`@JqMapped`)

Annotate hot records/POJOs with `@JqMapped` and add `io.hyperfoil.tools:jjq-mapper-processor` in `provided` scope:

```java
@JqMapped
public record CreateOrder(
        @JqName("order_id") String orderId,
        @JqRequired int quantity,
        @JqInclude(JqInclude.Include.NON_ABSENT) Optional<String> note) {}
```

- `JqMapper` auto-discovers generated `*_JqMapping` classes in the same package (or pre-register via `JqMappingRegistry`).
- If `maven-compiler-plugin` declares an explicit `<annotationProcessorPaths>`, **you must include `jjq-mapper-processor` there** — otherwise javac silently skips it and types fall back to reflection.
- Types using advanced reflection-only features (`@JsonValue`, `@JsonGetter`/`@JsonSetter`, `@JsonDeserialize(as/contentAs)`, field-level `@JsonAnySetter`/`@JsonAnyGetter`, non-default `@JsonAutoDetect(fieldVisibility)`, `@JsonbTypeSerializer`/`@JsonbTypeDeserializer`) automatically stay on the reflection path with zero wire drift.
- **GraalVM Native Image:** `jjq-mapper-processor` automatically emits minimal, condition-gated `META-INF/native-image/io.hyperfoil.tools/jjq-mapper-<slug>/reachability-metadata.json` (mapping constructors, POJO private-field handles, minimal enum methods/fields, polymorphic base metadata, and reflection-only fallbacks) so standalone `native-image` apps work out of the box with `JqMapper.create()` (disable with `-Ajjq.nativeImage.metadata=false`, override path with `-Ajjq.nativeImage.metadataPath=...`, or pre-register explicitly without `Class.forName` via `JqMappingRegistry.registerAll(builder)`). `jjq-core`'s `ByteOutput` automatically switches clean-ASCII string scanning (`>= 32` chars) to 4-char `char[]`-packed SWAR in native images (20.6–30.2x faster at 128–2048 chars), and `jjq-core`'s bundled `META-INF/native-image/io.hyperfoil.tools/jjq-core/native-image.properties` build-time initializes `ByteOutput` plus stateless `VarHandle`/table/Vector-SPI classes (pruning FFM `MemorySegment` and unused `jjq-vector` SPIs and constant-folding `VarHandle` codecs) while keeping `JqValues$DupHashSeed` runtime-initialized in both standalone `native-image` and `jjq-quarkus` builds (preserve those flags manually only if packaging strips `META-INF/native-image/` resources).

## Jakarta JSON-B 3.0 (`jjq-jsonb`)

```java
import jakarta.json.bind.*;
import jakarta.json.bind.config.*;

try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
        .withNullValues(false)
        .withPropertyOrderStrategy(PropertyOrderStrategy.LEXICOGRAPHICAL))) {
    String json = jsonb.toJson(dto);
    MyDto back = jsonb.fromJson(json, MyDto.class);
}
```

- `JjqJsonb` is picked up automatically via `META-INF/services/jakarta.json.bind.spi.JsonbProvider`.
- Supports `JsonbConfig`, `JsonbAdapter`, `JsonbSerializer`/`JsonbDeserializer` (including directional one-sided pairs), JSON-P values, `@JsonbDateFormat` (including `##time-in-millis` and custom locales under default config), `@JsonbNumberFormat`, `@JsonbVisibility`, `@JsonbTypeInfo`, and Jakarta CDI injection (when CDI is present).
- For zero-copy HTTP servers, `JjqJsonb` also exposes `writeToBuffer(obj, type, byteOutput, charset, compact)` and `fromJsonBytes(bytes, off, len, type, charset, borrowed)`.

## Critical Pitfalls to Avoid

1. **Use `fromJsonStrict` on untrusted input, not `fromJson`.** `fromJson` tolerates trailing content; `fromJsonStrict` rejects trailing tokens, bad UTF-8, duplicate keys, and excessive nesting.
2. **Annotation precedence:** Native `@Jq*` annotations always win over bridged Jackson/JSON-B annotations, which win over defaults.
3. **Do not combine `@JqName` and `@JqField` on the same field/component.** `@JqName` is a direct-key rename; `@JqField` compiles a jq expression.
4. **Nullable fields & defaults:** Absent keys and JSON `null` bind `null` for boxed types and zero values for primitives (unless `failOnNullForPrimitives(true)`). Nulls are serialized by default unless configured via `@JqInclude` or `serializationInclusion(NON_NULL | NON_ABSENT | NON_EMPTY | NON_DEFAULT)`.
5. **Mix-ins and custom converters:** Registering `.addMixIn(...)` or `.registerConverter(...)` on `JqMapper.builder()` overrides any pre-registered `GeneratedMapping` or `EnumBinding` for that type so custom wire semantics always apply.
6. **Do not rebuild `JqMapper` per request.** Build once and share across threads; use `mapper.toBuilder()` if you need a derived variant (e.g., per-endpoint view or naming).

## Detailed Reference

For the full side-by-side annotation matrix (jjq ↔ Jackson ↔ JSON-B) and builder options, read [references/annotations.md](./references/annotations.md).
