# jjq-mapper-jackson

Bridges Jackson annotations into [jjq-mapper](../jjq-mapper), allowing existing Jackson-annotated DTOs to work with jjq's data binding without duplicate annotations. Works with **both Jackson 2.x and Jackson 3.x** — Jackson 3 kept the `com.fasterxml.jackson.annotation.*` artifact and package shared with the 2.x line, so one bridge serves both generations (parity with a real Jackson 3 mapper is pinned by `Jackson3ParityTest`).

## Quick Start

Add the dependency alongside `jjq-mapper`:

```xml
<dependency>
    <groupId>io.hyperfoil.tools</groupId>
    <artifactId>jjq-mapper-jackson</artifactId>
    <version>${jjq.version}</version>
</dependency>
```

The bridge is discovered automatically via `ServiceLoader` — no code changes needed:

```java
JqMapper mapper = JqMapper.create(); // auto-discovers the Jackson bridge

record User(@JsonProperty("full_name") String name, @JsonIgnore String secret, int age) {}

User user = mapper.fromJqValue(json, User.class);
// Reads from "full_name", ignores "secret"
```

Or register explicitly via the builder:

```java
JqMapper mapper = JqMapper.builder()
    .bridge(new JacksonAnnotationBridge())
    .build();
```

## Supported Annotations

| Jackson Annotation | Effect |
|---|---|
| `@JsonProperty("name")` / `access` / `required` | Field name override, `READ_ONLY`/`WRITE_ONLY` access, required presence |
| `@JsonAlias({"a", "b"})` | Alternate wire names accepted during deserialization |
| `@JsonGetter` / `@JsonSetter` | Custom property getter/setter naming (field-backed and standalone) |
| `@JsonIgnore` | Exclude field or accessor |
| `@JsonIgnoreProperties({"a", "b"})` / `ignoreUnknown` | Class-level field exclusion and per-type unknown-property handling |
| `@JsonIgnoreType` | Exclude properties whose type carries `@JsonIgnoreType` |
| `@JsonInclude(...)` | `ALWAYS`, `NON_NULL`, `NON_ABSENT`, `NON_EMPTY`, `NON_DEFAULT` inclusion |
| `@JsonPropertyOrder` / `alphabetic` | Explicit or alphabetical serialization order |
| `@JsonNaming` | Type-level naming strategy (Jackson 2 and 3 naming strategy classes) |
| `@JsonCreator` | Delegating and property-based factory methods and constructors |
| `@JsonValue` | Single-value serialization (and enum wire values) |
| `@JsonFormat` | Date/time patterns, timezone, locale, and `Shape.STRING`/`Shape.NUMBER` |
| `@JsonTypeInfo` / `@JsonSubTypes` / `@JsonTypeName` | Discriminator-based polymorphism (including inherited on superclasses/interfaces) |
| `@JsonAnyGetter` / `@JsonAnySetter` | Dynamic extra properties on methods (including non-public) and `Map` fields |
| `@JsonView` | View-filtered serialization and deserialization |
| `@JsonAutoDetect` | Getter/field visibility (`fieldVisibility = NONE`, getter/is-getter thresholds) |
| `@JsonDeserialize(as, contentAs, builder)` | Concrete target/element types and builder-based deserialization (Jackson 2 & 3) |
| `@JsonIdentityInfo` (`PropertyGenerator`) | Object identity deduplication and scalar reference resolution |
| `@JsonUnwrapped` / `@JsonRootName` | Flattened nested objects and root-value wrapping/unwrapping |
| `@JsonManagedReference` / `@JsonBackReference` | Bidirectional parent/child cycle handling |
| `@JsonPropertyDescription` | Metadata exposed to OpenAPI/schema generators |

## Priority

When multiple annotation systems are present on the same field:

1. **jjq annotations** (`@JqField`, `@JqIgnore`, `@JqInclude`, `@JqNaming`, `@JqConverter`) — always win
2. **Jackson annotations** — used as fallback when jjq annotations are absent
3. **Default** — Java field name, include all

```java
record Mixed(
    @JqField(".custom") String name,           // @JqField wins — reads from ".custom"
    @JsonProperty("score") double rating,      // Jackson bridge — reads from "score"
    String plain                               // default — reads from "plain"
) {}
```

## Dependencies

This module depends only on `jackson-annotations` (not `jackson-databind`), keeping the dependency footprint minimal. Compatible with Jackson 2.x (as bundled by Quarkus 3.x) and Jackson 3.x (`tools.jackson.*`, as used by Quarkus 4): both generations read the same `com.fasterxml.jackson.annotation.*` classes, so annotated DTOs and this bridge work unchanged on either classpath.

## Works With

- Java records and POJOs (via `@JqMapped` or reflection fallback)
- `JqMapper.create()` (ServiceLoader) and `JqMapper.builder()` (explicit)
- All jjq-mapper features: `@JqNaming`, `@JqInclude`, `@JqConverter`
