# jjq Formats, Validation, Diff, Query Languages & CLI

## YAML (`io.hyperfoil.tools:jjq-yaml`)

Dependency-free native byte parser and block/flow emitter. Same `JqProgram` queries work on parsed YAML.

```java
import io.hyperfoil.tools.jjq.yaml.*;

// Parse (prefer byte[] over String; STRICT rejects duplicate keys)
JqValue doc = JqYaml.parse(utf8Bytes);
JqValue strict = JqYaml.parse(utf8Bytes, YamlOptions.STRICT);
List<JqValue> docs = JqYaml.parseAll(utf8Bytes);       // multi-doc ("---")
JqArray allDocs = JqYaml.parseAllAsArray(utf8Bytes);

// Emit (pooled StringBuilder / direct ByteOutput)
String yaml = JqYaml.toYaml(doc);
byte[] bytes = JqYaml.toYamlBytes(doc);
JqYaml.toYaml(doc, outputStream);
String multi = JqYaml.toYamlAll(docs);                 // "---"-separated
byte[] multiBytes = JqYaml.toYamlAllBytes(docs);

// YAML <-> Java POJOs/records (when jjq-mapper is on the classpath)
YamlMapper yamlMapper = YamlMapper.create(JqMapper.create(), YamlEmitOptions.DEFAULT);
MyConfig cfg = yamlMapper.readValue(Path.of("config.yaml"), MyConfig.class);
byte[] out = yamlMapper.writeValueAsBytes(cfg);
```

- **Gotcha:** YAML 1.2 plain-scalar quote rules apply — `'` and `"` inside an unquoted scalar do not suppress `: ` or ` #`. Quote the scalar or use a block scalar (`|`) for literal text containing `: ` or ` #`.
- **Gotcha:** Parsed trees from `byte[]` hold deferred string slices into the input array (do not mutate pooled input arrays until consumed). Comments, tags, and anchors do not survive round-trips.

## XML (`io.hyperfoil.tools:jjq-xml`)

Dependency-free native byte parser and emitter (no StAX/Xerces runtime overhead), XXE-hardened (DOCTYPE and external entity references are always rejected).

Projection rules (xq-compatible):
- Attributes → `@name` keys; element text → `#text`; repeated sibling elements → `JqArray`; single child → singleton; empty/whitespace element → `JqNull`; namespace declarations retained as `@xmlns` / `@xmlns:prefix`.

```java
import io.hyperfoil.tools.jjq.xml.*;

// Parse (prefer byte[]; optional numeric coercion and custom maxDepth)
JqValue doc = JqXml.parse(utf8Bytes);
JqValue coerced = JqXml.parse(utf8Bytes, XmlOptions.COERCE_NUMBERS);
JqValue bounded = JqXml.parse(reader, new XmlOptions(false, 256));

// Emit (compact by default; pretty-print and XML declaration via XmlEmitOptions)
String compact = JqXml.toXml(doc);
String pretty = JqXml.toXml(doc, XmlEmitOptions.PRETTY.withXmlDeclaration(true));
byte[] bytes = JqXml.toXmlBytes(doc);
JqXml.toXml(doc, outputStream);
JqXml.toXml(doc, writer);
```

- **Gotcha:** Emission requires a single-key root `JqObject` (root `JqArray` is rejected). Numbers and booleans are accepted in `@attr` and `#text`. Illegal XML 1.0 characters (C0 controls, `0xFFFE`, `0xFFFF`, unpaired surrogates) throw `JqXmlException`.
- **Gotcha:** Single child vs repeated siblings changes shape (`.items.item` vs `.items.item[]`) — write jq filters defensively if cardinality can be 1 or N.

## JSON Schema (`io.hyperfoil.tools:jjq-schema`)

Zero-dependency JSON Schema validator (2020-12 subset, draft-07 compatible). Compile once and share across threads.

```java
import io.hyperfoil.tools.jjq.schema.JqSchema;

JqSchema schema = JqSchema.compile(JqValues.parse(schemaBytes));
boolean ok = schema.isValid(instance);        // fast boolean check
JqArray errors = schema.validate(instance);   // detailed error array (empty when valid)
```

## Structural Diff & RFC 6902 Patch (`jjq-core` — `io.hyperfoil.tools.jjq.diff`)

```java
import io.hyperfoil.tools.jjq.diff.*;

JqArray patch = JqDiff.diff(source, target);           // RFC 6902 JSON Patch array
JqValue patched = JqPatch.apply(source, patch);        // returns target
List<JqDiffEntry> entries = JqDiff.compare(source, target);
String pretty = JqDiff.render(source, target);         // human-readable diff
```

## SQL/JSONPath & JSONata

- `jjq-jsonpath`: `JqProgram p = JsonpathToJq.compile("$.items[*].price");` (or pass `JsonpathToJq.Mode.STRICT` / `LAX`; inspect jq output with `JsonpathToJq.convert(...)`).
- `jjq-jsonata`: `JqProgram p = JsonataCompiler.compile("$sum(items.price)");` (or `JsonataCompiler.toJq(...)`).

## Jackson 3 & fastjson2 Adapters

- `jjq-jackson` (Jackson 3, `tools.jackson.*`): `new JacksonJqEngine(jsonMapper)`, `JacksonConverter.fromJsonNodeLazy(node)`, `JqValueModule` (native `JqValue` fields inside Jackson POJOs). Do **not** combine with `jjq-quarkus`.
- `jjq-fastjson2`: `new FastjsonEngine()`, `FastjsonEngine.fromJsonLazy(json)`.

## CLI (`jjq-cli`)

Supports JSON, NDJSON, YAML, and XML with the same jq filters:

```bash
# Compact sorted JSON
jjq -c -S '.users[] | {name, email}' data.json

# Parallel NDJSON on large files (>= 1 MiB)
jjq -P -c 'select(.status >= 500)' access.ndjson

# Cross-format conversion (YAML <-> JSON <-> XML)
jjq --input-format yaml --output-format json '.spec.replicas' deploy.yaml
jjq --input-format xml -c '.root.item' data.xml

# End-of-options separator and exit-status check (0=truthy, 1=false/null, 4=empty)
jjq -e -- '.enabled' config.json
```
