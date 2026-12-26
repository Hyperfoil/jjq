# jjq-yaml

YAML parsing, querying, emission, and POJO mapping via jjq's [JqValue](../jjq-core) tree.

## Quick Start

```xml
<dependency>
    <groupId>io.hyperfoil.tools</groupId>
    <artifactId>jjq-yaml</artifactId>
    <version>${jjq.version}</version>
</dependency>
```

```java
import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.yaml.JqYaml;

// Parse directly from UTF-8 bytes (avoids intermediate String copy) or String
JqValue config = JqYaml.parse(Files.readAllBytes(Path.of("config.yaml")));

// Query with jq expressions
String version = JqProgram.compile(".java.version").apply(config).stringValue();
long optCount = JqProgram.compile(".java.opts | length").apply(config).longValue();
```

## Multi-Document YAML

Kubernetes manifests and other multi-document YAML streams (`---` separated) are supported:

```java
// As a List — iterate documents individually (also accepts byte[], InputStream, or Reader)
List<JqValue> docs = JqYaml.parseAll(manifest);
for (JqValue doc : docs) {
    System.out.println(doc.getField("kind").stringValue());
}

// Emit multiple documents separated by "---"
String multiYaml = JqYaml.toYamlAll(docs);
byte[] multiUtf8 = JqYaml.toYamlAllBytes(docs);

// As a JqArray — query across all documents with jq (accepts String, byte[], or InputStream)
JqArray resources = JqYaml.parseAllAsArray(manifest);
List<JqValue> names = JqProgram.compile(".[].metadata.name").applyAll((JqValue) resources);
```

## Type Mapping

| YAML | JqValue |
|------|---------|
| Mapping | `JqObject` |
| Sequence | `JqArray` |
| String | `JqString` |
| Integer (decimal, hex `0xFF`, octal `077`, binary `0b1010`) | `JqNumber` |
| Float (including `.inf`, `-.inf`, `.nan`) | `JqNumber` |
| Boolean (`true`/`false`, `yes`/`no`, `on`/`off`) | `JqBoolean` |
| Null (`null`, `~`) | `JqNull` |

## Features

- **Native byte-based parser** — parses UTF-8 YAML straight to `JqValue` with no
  intermediate token/event/node tree (depth-indexed schema key sharing, deferred
  strings, direct integer/decimal parsing, zero-overhead strict duplicate-key mode)
- **Native block-style emitter** — `JqValue` trees back to YAML with no dependencies
  (scalars that would reparse as another type are quoted automatically)
- **YAML anchors and aliases** — resolved transparently (including `<<` merge keys)
- **Merge keys (`<<`)** — flattened into the parent mapping
- **Flow and block styles** — both supported (`{a: 1}` and `a: 1`)
- **Round-trip to JSON** — parse YAML, then `toJsonString()` for JSON output

## Plain-scalar quotes

YAML 1.2 treats `'` and `"` as indicators only at the start of a scalar.
Inside a plain scalar they are ordinary characters, so `: ` still starts a
mapping value and ` #` still starts a comment. Quote the whole scalar or use
a block scalar (`- |`) when a shell command or message contains those
sequences literally.

## Emitting YAML

```java
JqValue config = JqYaml.parse("name: Alice\nage: 30\n");
JqValue fromBytes = JqYaml.parse(utf8Bytes);                 // zero-copy over UTF-8 bytes
JqValue fromSlice = JqYaml.parse(utf8Bytes, offset, length); // slice overload
JqValue strict = JqYaml.parse(utf8Bytes, YamlOptions.STRICT); // rejects duplicate keys
JqValue fromStream = JqYaml.parse(inputStream);
JqValue fromReader = JqYaml.parse(reader);

String yaml = JqYaml.toYaml(config);
byte[] utf8 = JqYaml.toYamlBytes(config); // direct UTF-8 via pooled ByteOutput
JqYaml.toYaml(config, byteOutput);         // append directly into a ByteOutput

try (var out = Files.newOutputStream(path)) {
    JqYaml.toYaml(config, out);           // streams via pooled ByteOutput
}
JqYaml.toYaml(config, writer);
JqYaml.toYamlAll(docs, outputStream);     // multi-document stream ("---" separated)
```

When using the `byte[]` overloads (`parse` / `parseAll`), the parsed tree may retain
references to the input array for deferred strings until materialized; do not mutate
pooled arrays until after the parsed value is consumed.

Emission writes block-style YAML by default with the dependency-free emitter
(scalars that would reparse as another type are double-quoted automatically).
`YamlEmitOptions` selects the indent width (1-10) and block/flow rendering per
collection kind; the default (`2`, block everywhere) reproduces the historical
output exactly. The tree carries no comments, styles, tags, or anchor names,
so those do not survive emission; aliases are resolved and `<<` merges are
flattened at parse time.

## YAML → Java Object Mapping

With `jjq-mapper` on the classpath (optional dependency), parse YAML directly into records or POJOs:

```java
import io.hyperfoil.tools.jjq.mapper.JqMapper;

record ServerConfig(String host, int port) {}

JqMapper mapper = JqMapper.create();
ServerConfig config = JqYaml.fromYaml(yamlString, mapper, ServerConfig.class);

// From bytes, streams, readers, and with generic types (e.g., List<ServerConfig>)
ServerConfig fromBytes = JqYaml.fromYaml(utf8Bytes, mapper, ServerConfig.class);
ServerConfig fromStream = JqYaml.fromYaml(inputStream, mapper, ServerConfig.class);
java.lang.reflect.Type listType = ...;
List<ServerConfig> all = JqYaml.fromYaml(yamlString, mapper, listType);

// Or use the YamlMapper facade (byte-direct file/stream reading + emit options)
YamlMapper yamlMapper = YamlMapper.create(mapper, YamlEmitOptions.DEFAULT);
ServerConfig fromFile = yamlMapper.readValue(Path.of("server.yaml"), ServerConfig.class);
byte[] yamlBytes = yamlMapper.writeValueAsBytes(fromFile);
yamlMapper.writeValue(outputStream, fromFile);
```

Works with `@JqField`, `@JqIgnore`, `@JqInclude`, `@JqNaming`, `@JqConverter`, and Jackson/JSON-B annotation bridges. See [jjq-mapper](../jjq-mapper/README.md).

## Jackson Migration

`JqValue` provides Jackson-compatible navigation aliases for mechanical migration:

```java
// Jackson:  node.path("server").path("host").asText("")
// jjq:     value.path("server").path("host").asText("")

// Jackson:  if (node.path("config").isMissingNode()) ...
// jjq:     if (value.path("config").isMissingNode()) ...

// Jackson:  YAML.writeValue(file, config)
// jjq:     JqYaml.toYaml(mapper.toJqValue(config), outputStream)

// Jackson:  YAML.readValue(yaml, Config.class)
// jjq:     JqYaml.fromYaml(yaml, mapper, Config.class)
```

## Example: Querying Application Config

```yaml
# application.yaml
database:
  primary:
    host: db.example.com
    port: 5432
  replicas:
    - host: replica1.example.com
    - host: replica2.example.com
```

```java
JqValue config = JqYaml.parse(yamlString);

// Primary host
String host = JqProgram.compile(".database.primary.host")
    .apply(config).stringValue();
// -> "db.example.com"

// All replica hosts
List<JqValue> replicas = JqProgram.compile(".database.replicas[].host")
    .applyAll(config);
// -> ["replica1.example.com", "replica2.example.com"]

// Convert to JSON
String json = config.toJsonString();
```

## Performance

Measured with JMH (`YamlParseBaselineBenchmark`), 3 forks, 5+5 iterations, `-prof gc`,
JDK 27 Temurin. All parsers read the same `String` input (`JqYaml.parse(String)`,
Jackson 3.2.3 `YAMLMapper.readTree(String)`, SnakeYAML 2.6 `Yaml.load(String)`);
`JqYaml.parse(byte[])` avoids the `String` → UTF-8 copy when starting from raw bytes.

### Parse Latency (average time per op, lower is better)

| Input | jjq-yaml (lenient) | jjq-yaml (strict) | Jackson 3 YAML | SnakeYAML 2.6 | vs Jackson | vs SnakeYAML |
|-------|--------------------|-------------------|----------------|---------------|------------|--------------|
| `config` 2KB | **5.9 us** | — | 45.3 us | 67.1 us | **7.6x** | **11.3x** |
| `config` 100KB | **345 us** | **343 us** | 3,342 us | 5,379 us | **9.7x** | **15.6x** |
| `maps` 100KB | **450 us** | **445 us** | 3,237 us | 4,687 us | **7.2x** | **10.4x** |
| `mixed` 100KB | **382 us** | **390 us** | 3,264 us | 5,496 us | **8.5x** | **14.4x** |

### Heap Allocation (`gc.alloc.rate.norm`, lower is better)

| Input | jjq-yaml (lenient) | jjq-yaml (strict) | Jackson 3 YAML (reduction) | SnakeYAML 2.6 (reduction) |
|-------|--------------------|-------------------|----------------------------|---------------------------|
| `config` 2KB | **9.4 KB** | — | 116 KB (**12.3x**) | 149 KB (**15.9x**) |
| `config` 100KB | **389 KB** | **389 KB** | 7.60 MB (**20.0x**) | 11.28 MB (**29.7x**) |
| `maps` 100KB | **785 KB** | **785 KB** | 7.47 MB (**9.7x**) | 10.77 MB (**14.1x**) |
| `mixed` 100KB | **381 KB** | **381 KB** | 8.33 MB (**22.4x**) | 11.30 MB (**30.4x**) |

Where the speedup and 10–30x allocation reduction come from:

- **Direct tree construction** — `YamlParser` parses UTF-8 bytes straight into `JqValue`
  with no intermediate token stream, event layer, or AST node tree.
- **Single-pass scanning** — indentation peeking, plain-scalar line scanning, comment
  detection, and inline value continuation run directly over `byte[]` without regexes.
- **Depth-indexed schema key sharing** — repeated sibling mappings (e.g., sequences of
  configs/objects) match incoming key bytes speculatively against the previous mapping's
  `String[]` keys at the same nesting depth and share the key array with zero key allocation.
- **Deferred strings & direct numbers** — plain and escape-free quoted strings defer
  `String` materialization over the input byte slice; integers and canonical decimals
  parse directly into `JqNumber` without intermediate `BigDecimal` or `String` allocations.
- **Zero-overhead strict mode** — `YamlOptions.STRICT` detects duplicate keys inline via
  `JqObject.Builder` and a reusable open-addressed hash table, matching lenient latency
  with identical allocation (0 B/op overhead).

## Dependencies

This module is dependency-free at compile scope (only `jjq-core`, plus optional
`jjq-mapper` integration): parsing (`YamlParser`) and emission (`YamlEmitter`)
are hand-rolled with no third-party libraries.
[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml/) (see `${snakeyaml.version}`
in the root `pom.xml`) remains as a *test-scope* dependency only, as the
reference implementation for the differential test suite
(`YamlDifferentialTest`).
