# jjq-jackson

Jackson 3 databind integration for jjq — provides `JsonNode` <-> `JqValue` conversion, a high-level
`JacksonJqEngine`, and a Jackson `JacksonModule` for native `JqValue` serialization in POJOs.

Targets Jackson 3 (`tools.jackson.*`, e.g. as bundled by Quarkus 4). For Jackson 2
(`com.fasterxml.jackson.databind.*`), use a 0.2.4-or-older release of this module.

## Dependencies

```xml
<dependency>
    <groupId>io.hyperfoil.tools</groupId>
    <artifactId>jjq-jackson</artifactId>
    <version>${jjq.version}</version>
</dependency>
```

Depends on `jjq-core` and `tools.jackson.core:jackson-databind` (version managed by parent POM).

## Jackson Module

Register `JqValueModule` on any Jackson 3 mapper to natively serialize and deserialize
`JqValue` fields in POJOs — no manual conversion needed:

```java
import tools.jackson.databind.json.JsonMapper;
import io.hyperfoil.tools.jjq.jackson.JqValueModule;
import io.hyperfoil.tools.jjq.value.*;

JsonMapper mapper = JsonMapper.builder()
    .addModule(new JqValueModule())
    .build();
```

Once registered, any class with `JqValue` fields works automatically:

```java
public record MyEntity(String name, JqValue metadata) {}

// Serialize
var metadata = JqObject.of(Map.of("key", JqString.of("value")));
String json = mapper.writeValueAsString(new MyEntity("test", metadata));
// {"name":"test","metadata":{"key":"value"}}

// Deserialize
MyEntity restored = mapper.readValue(json, MyEntity.class);
```

### Standalone serialization

`JqValue` instances can be serialized and deserialized directly:

```java
// Serialize any JqValue type
String json = mapper.writeValueAsString(JqArray.of(List.of(JqNumber.of(1), JqString.of("two"))));
// [1,"two"]

// Deserialize to JqValue
JqValue value = mapper.readValue("{\"name\":\"Alice\",\"age\":30}", JqValue.class);

// Deserialize to specific subtypes
JqObject obj = mapper.readValue("{\"x\":1}", JqObject.class);
JqArray arr = mapper.readValue("[1,2,3]", JqArray.class);
```

### How it works

- **Serializer** (`JqValueSerializer`) streams directly to Jackson's `JsonGenerator` without
  intermediate String allocation. Uses int/long/double/BigDecimal generator methods for exact
  numeric representation. NaN and Infinity serialize as JSON `null` (matching jq behavior).

- **Deserializer** (`JqValueDeserializer`) reads directly from Jackson's `JsonParser` without
  building an intermediate `JsonNode` tree. Preserves `long` for integers and `BigDecimal` for
  exact decimals. JSON `null` deserializes to `JqNull.NULL` (not Java `null`).

- **Module** (`JqValueModule`) registers handlers for the sealed `JqValue` interface and all
  six concrete subtypes, so fields declared with specific types (e.g., `JqObject metadata`)
  are also handled.

## JacksonJqEngine

High-level API for applying jq filters to Jackson `JsonNode` trees:

```java
import io.hyperfoil.tools.jjq.jackson.JacksonJqEngine;
import io.hyperfoil.tools.jjq.JqProgram;

JacksonJqEngine engine = new JacksonJqEngine(mapper);
// Or with a default JsonMapper: new JacksonJqEngine()

// One-shot: parse, compile, execute, convert back
List<JsonNode> results = engine.apply(".users[] | .name", jsonNode);

// From JSON string directly (parses with the engine's mapper)
List<JsonNode> fromString = engine.apply(".users[] | .name", jsonString);

// Serialize results back to a JSON string
String out = engine.applyToString(program, input);

// Pre-compiled for repeated use (recommended)
JqProgram program = engine.compile(".users[] | {name, email}");
List<JsonNode> r1 = engine.apply(program, request1);
List<JsonNode> r2 = engine.apply(program, request2);

// First result only
JsonNode first = engine.applyFirst(program, input);

// With variables
Environment env = new Environment();
env.setVariable("target", JqString.of("Alice"));
List<JsonNode> filtered = engine.apply(program, input, env);
```

The engine internally uses lazy conversion (`JacksonConverter.fromJsonNodeLazy`) so only
accessed fields are converted. Identity passthrough is optimized — if the filter returns the
input unchanged, the original `JsonNode` is returned without reconstruction.

## JsonNode <-> JqValue Conversion

For direct conversion without the engine:

```java
import io.hyperfoil.tools.jjq.jackson.JacksonConverter;

// Jackson -> jjq (eager — converts entire tree)
JqValue jqValue = JacksonConverter.fromJsonNode(jsonNode);

// Jackson -> jjq (lazy — nested elements converted on access)
JqValue lazy = JacksonConverter.fromJsonNodeLazy(jsonNode);

// jjq -> Jackson
JsonNode node = JacksonConverter.toJsonNode(jqValue);
JsonNode node = JacksonConverter.toJsonNode(jqValue, customMapper);
```

### Lazy vs eager conversion

- **`fromJsonNodeLazy`** (default in `JacksonJqEngine`) — wraps Jackson `ObjectNode`/`ArrayNode`
  lazily. Nested elements are only converted when the filter accesses them. Best for large documents
  where the filter touches a subset of fields.

- **`fromJsonNode`** — converts the entire tree eagerly. Best for small documents or when the filter
  accesses most fields.

The lazy threshold is configurable: objects with <= 16 fields (default) are converted eagerly.
Set via system property: `-Djjq.jackson.lazy.eagerObjectThreshold=8`.

## Spring Boot Integration

With `JqValueModule` registered, Spring's Jackson 3 `JsonMapper` natively handles `JqValue`.
Jackson 3 mappers are immutable — register the module at builder time:

```java
import tools.jackson.databind.json.JsonMapper;
import io.hyperfoil.tools.jjq.jackson.JqValueModule;

JsonMapper mapper = JsonMapper.builder()
    .addModule(new JqValueModule())
    .build();
```

For Spring Framework 7 / Spring Boot 4 (Jackson 3 by default), contribute the module
through the framework's `JsonMapper` builder customizer instead of mutating a mapper
instance. After registration, `@RequestBody JqValue` and `@ResponseBody JqValue` work
in Spring MVC controllers, and any `@RestController` returning POJOs with `JqValue`
fields serializes correctly.

## Quarkus Integration

In Quarkus 4 (Jackson 3), register the module via a CDI producer for the mapper builder:

```java
import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.databind.json.JsonMapper;
import io.hyperfoil.tools.jjq.jackson.JqValueModule;

@Singleton
public class JqValueMapperCustomizer implements JsonMapperBuilderCustomizer {
    @Override
    public void customize(JsonMapper.Builder builder) {
        builder.addModule(new JqValueModule());
    }
}
```
