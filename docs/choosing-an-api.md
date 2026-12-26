# Choosing the Right jjq Module and API

jjq is split into focused modules so you only pull what you need (`jjq-core` has zero dependencies). Use the tables below to pick the right module and method for your scenario.

---

## 1. JSON Parsing & Querying (`jjq-core`, optional `jjq-vector`)

| Scenario | Best API | Why |
|---|---|---|
| Extract a few fields from a large raw JSON payload (`byte[]`), trusted input | `program.apply(byte[])` or `program.applyToBytes(byte[])` | Skips unvisited subtrees directly over UTF-8 bytes without allocating a `JqValue` tree (ns-scale on multi-MB docs). |
| Same as above, **untrusted / HTTP input** | `program.applyStrict(byte[], ParseOptions.defaults())` or `applyStrictToBytes(...)` | Validates RFC 8259 grammar, UTF-8, nesting depth, and duplicate keys (`DuplicatePolicy.REJECT`) without building a parse tree — static path/projection queries extract and validate in a single walk (~500 B allocated on 1 MiB payloads). Use `DuplicatePolicy.TRUST_UNIQUE` when keys are known unique to skip duplicate checks and enable `jjq-vector`'s whole-document SIMD validator (under `TRUST_UNIQUE`, duplicate keys are not detected; `KEEP_LAST` builds a full tree). |
| Run **multiple** different jq queries or sparse `@JqField` projections on the same large JSON | `JqDocument doc = JqValues.parseDocument(byte[])` (or `parseDocumentStrict`) → `program.apply(doc)` / `mapper.fromDocument(doc, Cls)` | Single-pass flat `long[]` tape; lazy views materialize only touched fields across repeated queries. |
| Add, override, or remove a few keys on a large lazy JSON object and re-serialize | `JqObject.with(...)`, `without(...)`, `merge(...)`, or `withOverlay(...)` on `doc.toLazyJqValue()` | Tape-preserving copy-on-write overlay avoids interning/materializing untouched fields and splices raw spans directly on serialization. |
| Mutate heavily, diff, validate, or inspect most of a document in memory | `JqValue v = JqValues.parse(byte[])` (or `JqValues.parseStrict(byte[])`) | Eager immutable `JqValue` tree with deferred strings and zero-alloc VM queries (`program.apply(v)`). |
| Process huge **NDJSON / concatenated JSON** streams in O(1) memory | `program.applyStreamStrict(in, opts, consumer)` or `applyStreamStrictToBytes(in, opts, out)` | Streams one JSON value at a time (supports multi-line and concatenated `{...}{...}`); never buffers the whole file. |
| Process **JSON Lines** logs that may contain torn/damaged lines | `JqValues.streamLinesStrict(in, opts)` or `program.applyLineStreamStrict*(in, opts, out, onError)` | Frames strictly by newline (`\n` / `\r\n`), skips blank lines, reports damaged lines with their 1-based line number, and continues cleanly on the next line. |
| Process a huge top-level **JSON array** (`[{...}, ...]`) in O(1) memory | `program.applyArrayStreamStrict(in, opts, consumer)` or `applyArrayStreamStrictToBytes(...)` | Streams elements directly out of a root JSON array without loading the array into memory. |
| Validate & inspect keys of a multi-MB body **non-blocking, chunk by chunk** (Vert.x / Netty event loop) | `JsonChunkReader.strict(opts, handler)` (`feed` / `end`) | Push-fed strict RFC 8259 + UTF-8 + policy validator with SWAR string skipping and bounded O(depth + open keys) memory; never blocks or holds the body. |
| Query already-parsed `JqValue` for a single result (`.a.b`, `[...]`, `reduce`, `{...}`) | `program.apply(JqValue)` | Zero-allocation VM fast path (prefer over `applyAll` when expecting one value). |
| Query produces 0..N values (`.[]`, `.a, .b`, `range(n)`) | `program.applyAll(JqValue)` or `program.apply(JqValue, Consumer<JqValue>)` | Collects all outputs or streams them without allocating a `List`. |
| Running on **JDK 27+** with large JSON skipping, strict validation, or tape parsing | Add `jjq-vector` + JVM flag `--add-modules jdk.incubator.vector` | Opt-in SIMD kernels discovered via `ServiceLoader` (3–8x faster on large payloads); scalar fallbacks stay active if omitted. |

**Rule of thumb on inputs:** Always prefer `byte[]` over `String` when reading from network, files, or databases — `jjq-core` parses UTF-8 bytes directly and keeps deferred strings zero-copy until materialized.

---

## 2. JSON Serialization & Buffer Reuse (`jjq-core`)

| Scenario | Best API | Why |
|---|---|---|
| Serialize `JqDocument` or tape-backed `JqValue` to compact UTF-8 bytes | `doc.toJsonBytes()` / `doc.writeTo(out)` or `JqValues.serializeToBytes(lazy)` / `serializeToByteOutput(lazy)` | Zero-copy O(1) view for unmodified compact canonical payloads, sparse patching/span-copy for subtrees, and zero-materialization tape walk for spaced/pretty JSON. |
| Serialize eager `JqValue` to UTF-8 `byte[]` (HTTP, Kafka, DB `BYTEA`) | `JqValues.serializeToBytes(value)` (or `serializeToByteOutput(value)` for zero-copy buffer handoff) | Copies deferred UTF-8 string slices straight out without constructing `String`s. |
| Stream `JqValue` to `OutputStream` or `Writer` | `JqValues.serializeTo(value, outputStream)` / `JqValues.serializeTo(value, writer)` | Uses pooled `ByteOutput` / segmented `CharOutput`; zero intermediate `String`. |
| Tight serialization loops / custom framing | `ByteOutput out = JqValues.acquireByteBuffer()` (`writeByteBuffer` / `releaseByteBuffer`, and `discardByteBuffer` on catch) or `try (CharOutput out = CharOutput.acquire())` | Reuses exclusive buffers (`HybridPool`: thread-local on platform threads, striped lock-free pool on virtual threads). |
| Compact or pretty-printed `String` | `value.toJsonString()` / `JqValues.toPrettyJsonString(value)` | Pretty printing supports `PrettyPrintOptions` (default 2-space, `JACKSON`, etc.). |

---

## 3. Java Data Binding: JSON ↔ Records / POJOs

| Scenario | Best Module & API | Why |
|---|---|---|
| General Java records/POJOs, zero extra setup | `jjq-mapper` — `JqMapper.create()` + `fromJsonStrict(byte[], Class)` / `toJsonBytes(obj)` | Zero-dependency mapper with reflection fast paths and direct streaming serialization. |
| **Hot-path DTOs** (lowest latency, GraalVM native-image friendly) | Add `@JqMapped` + `jjq-mapper-processor` (`provided` scope) | Generates `*_JqMapping` at compile time (no runtime reflection/MethodHandles; 11–15x faster than Jackson on pre-parsed trees). |
| Generic types (`List<User>`, `Map<String, Item>`) | `mapper.fromJsonStrict(bytes, new TypeToken<List<User>>() {})` | Type-safe generic binding without raw casts. |
| Stream NDJSON or giant JSON arrays directly to Java objects | `mapper.streamFromJsonStrict(in, User.class)` / `mapper.streamArrayFromJsonStrict(in, User.class)` | O(single-record) memory, returns `Stream<T>` (use try-with-resources). |
| Existing DTOs annotated with **Jackson** (`@JsonProperty`, `@JsonInclude`, `@JsonTypeInfo`, `@JsonView`, `@JsonGetter`/`@JsonSetter`, `@JsonDeserialize`, etc.) | Add `jjq-mapper-jackson` | Auto-discovered via `ServiceLoader`; works with both Jackson 2.x and 3.x annotations (`jackson-annotations` only, no `jackson-databind`). |
| Existing DTOs annotated with **JSON-B** (`@JsonbProperty`, `@JsonbTransient`, `@JsonbTypeInfo`, etc.) on `JqMapper` | Add `jjq-mapper-jsonb` | Auto-discovered via `ServiceLoader`; bridges JSON-B annotations into `JqMapper`. |
| **Standards-compliant Jakarta JSON-B 3.0** (`Jsonb` / `JsonbBuilder` / `JsonbConfig`, adapters, serializers, CDI injection) | `jjq-jsonb` | Drop-in `JsonbProvider` passing **42/42 official JSON-B 3.0.4 TCK classes** with no Yasson/Parsson runtime dependency and near-`JqMapper` throughput. |
| Sparse projection from a large JSON doc into a small Java record | `@JqField(".deep.path")` + `mapper.fromJson(bytes, Summary.class)` or `mapper.fromDocument(doc, Summary.class)` | Uses on-demand byte path / tape extraction so untouched subtrees are never parsed. |

**Strict vs. Lenient:** Use `fromJsonStrict(...)` for HTTP/external input (rejects trailing garbage, malformed JSON, and duplicate keys). `fromJson(...)` is lenient on trailing tokens.

---

## 4. Quarkus 4 & Jakarta EE

| Scenario | Best Module & Approach | Why |
|---|---|---|
| **New or Jackson-free Quarkus 4 REST app** (maximum speed, smallest footprint) | `jjq-quarkus` (no `quarkus-jackson` / `quarkus-rest-jackson`) | Auto-enables `quarkus.jjq.rest-replacement=true`, serves plain/Jackson/JSON-B/record models, generates build-time `DirectReader`s, Vert.x `JsonCodec`, Qute `ValueResolver`, SmallRye OpenAPI filter, and native-image reflection metadata. Annotate hot DTOs with `@JqMapped`. |
| **Existing Quarkus 4 JSON-B app** (`quarkus-rest-jsonb` and/or `quarkus-rest-client-jsonb`) | Add `jjq-quarkus` alongside `quarkus-rest-jsonb` / `quarkus-rest-client-jsonb` | Replaces Yasson with `jjq-jsonb`, honors `JsonbConfigCustomizer` and ArC `@Inject` adapters/serializers, uses direct Vert.x `ByteBuf` I/O and build-time JSON-B bytecode generation (`JjqJsonbGeneratedRegistry`), and auto-sets `rest-replacement=false` so JSON-B owns non-`@JqMapped` models. |
| **Hibernate ORM** storing raw/semi-structured JSON with zero copy | `jjq-jakarta` (or `jjq-quarkus`) — `@JqValueColumn` (or `@JqValueColumn(lazy = true)` for multi-MB payloads) + `@Column(columnDefinition = "BYTEA")` on a `JqValue` field | Binary JDBC I/O (`JqValueJdbcType`), skips `String` round-trips and dirty-checking deep copies (`Immutability`). Opt into lazy tape-backed deserialization per column (`@JqValueColumn(lazy = true)` / `@JavaType(JqValueLazyJavaType.class)`) or globally (`jjq.hibernate.lazy-parse=true` / `quarkus.jjq.hibernate.lazy-parse=true`). |
| **Hibernate ORM** `@JdbcTypeCode(SqlTypes.JSON / JSON_ARRAY)` columns | `jjq-quarkus` registers `JjqFormatMapper` automatically (or `JqValueFormatMapper` from `jjq-jakarta`) | Works for `JqValue`, raw `String`, and (with `rest-replacement=true`) typed records/POJOs/collections. Add `jjq-xml` for `@XmlFormat` (`JjqXmlFormatMapper`). |
| **Non-Quarkus Jakarta EE / JAX-RS** (WildFly, Helidon, Jersey, etc.) | `jjq-jakarta` | Portable `MessageBodyReader`/`Writer`, `ParamConverterProvider`, `JqBadRequestExceptionMapper`, JPA `JqValueConverter`, and JSON-B `JqValue` serializers. |
| **Keep Jackson 3** (`JsonMapper`) and only need jq queries or `JqValue` inside Jackson POJOs | `jjq-jackson` (do **not** add `jjq-quarkus`) | `JacksonJqEngine`, lazy `JacksonConverter`, and `JqValueModule` for `tools.jackson.*`. |

---

## 5. YAML, XML, Validation, Diff, Other Query Languages & CLI

| Scenario | Module | Key Entry Points |
|---|---|---|
| Parse, query, or emit **YAML** (including multi-doc Kubernetes manifests) | `jjq-yaml` | `JqYaml.parse(byte[])`, `parseAll(...)`, `toYamlBytes(...)`, `toYamlAll(...)`, `YamlOptions.STRICT`, `YamlEmitOptions`, `YamlMapper` (with `jjq-mapper`). |
| Parse, query, or emit **XML** (xq-compatible projection, XXE-hardened, no StAX/Xerces) | `jjq-xml` | `JqXml.parse(byte[])`, `XmlOptions.COERCE_NUMBERS`, `new XmlOptions(coerce, maxDepth)`, `JqXml.toXml(val, XmlEmitOptions.PRETTY)`, `toXmlBytes(...)`. |
| Validate JSON against **JSON Schema** (2020-12 / draft-07) | `jjq-schema` | `JqSchema schema = JqSchema.compile(schemaVal)` → `schema.isValid(doc)` / `schema.validate(doc)` (immutable, thread-safe). |
| Compute or apply **RFC 6902 JSON Patch** / structural diffs | `jjq-core` (`io.hyperfoil.tools.jjq.diff`) | `JqDiff.diff(a, b)`, `JqPatch.apply(doc, patch)`, `JqDiff.compare(a, b)`, `JqDiff.render(a, b)`. |
| Run **SQL/JSONPath** expressions | `jjq-jsonpath` | `JsonpathToJq.compile("$.items[*].price")` (or `Mode.STRICT` / `Mode.LAX`). |
| Run **JSONata** expressions | `jjq-jsonata` | `JsonataCompiler.compile(expr)` / `JsonataCompiler.toJq(expr)`. |
| Command-line filtering of JSON, NDJSON (parallel `-P`), YAML, XML | `jjq-cli` | `jjq [opts] FILTER [FILE...]` (`--input-format`/`--output-format` `json\|yaml\|xml`, `-P` parallel NDJSON). |
| Bridge existing **fastjson2** code | `jjq-fastjson2` | `FastjsonEngine` (lazy/eager `JSONObject` ↔ `JqValue`). |

---

## 6. Common Pitfalls to Avoid

1. **Passing `String` when you already have `byte[]`**: `JqValues.parse(new String(bytes, UTF_8))` allocates a `String` and copies bytes twice. Pass `byte[]` directly to `JqValues.parse`, `JqValues.parseDocument`, `JqProgram.apply`, `JqMapper.fromJsonStrict`, `JqYaml.parse`, and `JqXml.parse`.
2. **Mutating pooled `byte[]` buffers after `parse(byte[])`**: Deferred strings (`JqString`) keep slices into the input `byte[]` until materialized. Copy the buffer or consume/materialize the value before reusing the array.
3. **Using lenient `fromJson` on untrusted HTTP input**: Always use `fromJsonStrict` / `parseStrict` / `applyStrict` with `ParseOptions.defaults()` at trust boundaries so trailing tokens, invalid UTF-8, excessive nesting, and duplicate keys are rejected (`TRUST_UNIQUE` skips duplicate-key detection). When logging parse errors on payloads that may contain credentials or PII, catch `JsonParseException` and log `e.safeMessage()` (or `e.reason()` / `e.line()` / `e.column()`) rather than `e.getMessage()`, which quotes up to 24 bytes of the offending input.
4. **Leaking pooled `ByteOutput` buffers on exceptions**: Always pair `JqValues.acquireByteBuffer()` with `try { ... } catch (Throwable t) { JqValues.discardByteBuffer(out); throw t; }` before calling `releaseByteBuffer` or `writeByteBuffer`.
5. **Re-compiling `JqProgram` or rebuilding `JqMapper`/`JqSchema` per request**: All three are immutable and thread-safe — compile/build once and share as `static final` or CDI `@Singleton`. Only `Environment` is mutable and must be created per invocation.
6. **Mixing `quarkus-jackson` and `jjq-quarkus`**: They are mutually exclusive and fail fast at build time. Use `jjq-jackson` if you want Jackson alongside `jjq-core`, or remove `quarkus-jackson` / `quarkus-rest-jackson` when using `jjq-quarkus`. (Note: `quarkus-rest-jsonb` *is* supported alongside `jjq-quarkus`!)
7. **Forgetting `jjq-mapper-processor` in explicit `annotationProcessorPaths`**: If your `maven-compiler-plugin` defines `<annotationProcessorPaths>`, you must explicitly list `jjq-mapper-processor`, or `@JqMapped` will silently fall back to reflection.
8. **Combining `@JqName` and `@JqField` on the same member**: `@JqName` is a direct-key rename; `@JqField` runs a jq expression. Combining both on one field is an error.

---

## Further Reading

- [User Guide (CLI, Core API, Enterprise Patterns, jq Reference)](./guide.md)
- [Migrating from Jackson / JSON-B to jjq-quarkus](./migration-jackson.md)
- [Performance & Benchmarks](./performance.md)
- Module READMEs: [jjq-mapper](../jjq-mapper/README.md), [jjq-mapper-processor](../jjq-mapper-processor/README.md), [jjq-jsonb](../jjq-jsonb/README.md), [jjq-quarkus](../jjq-quarkus/README.md), [jjq-yaml](../jjq-yaml/README.md), [jjq-xml](../jjq-xml/README.md), [jjq-vector](../jjq-vector/README.md), [jjq-schema](../jjq-schema/README.md)
