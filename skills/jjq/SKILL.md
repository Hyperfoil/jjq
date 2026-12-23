---
name: jjq
description: >-
  Guides module selection and idiomatic high-performance usage of jjq (Hyperfoil/jjq)
  in Java 22+ projects: JSON parsing, jq querying, on-demand byte[] extraction,
  JqDocument tape queries, NDJSON/array streaming, pooled serialization, YAML/XML
  parsing and emission, JSON Schema validation, RFC 6902 diff/patch, JSONPath/JSONata,
  CLI usage, and JDK 27 SIMD acceleration (jjq-vector). Use when choosing a jjq module
  or API, optimizing JSON/YAML/XML workloads, or troubleshooting jjq-core/CLI usage.
license: Apache-2.0
metadata:
  author: Hyperfoil
  version: "0.3.1"
---

# jjq — Module Selection & Core Usage

`jjq` is a modular, pure-Java 22+ JSON/YAML/XML engine and jq bytecode VM (`io.hyperfoil.tools:jjq-*`). `jjq-core` has zero external dependencies.

## Which Module Should I Use?

| Goal | Artifact (`io.hyperfoil.tools:*`) | Notes |
|---|---|---|
| Parse/serialize JSON, run jq filters, RFC 6902 diff/patch | `jjq-core` | Zero dependencies; always start here. |
| Map JSON ↔ Java records/POJOs (fast, native-image friendly) | `jjq-mapper` (+ `jjq-mapper-processor` `provided`) | See `jjq-mapper` skill for binding & bridges. |
| Reuse existing Jackson or JSON-B annotations with `JqMapper` | `jjq-mapper-jackson` / `jjq-mapper-jsonb` | Auto-discovered via `ServiceLoader`. |
| Drop-in Jakarta JSON-B 3.0 provider (`Jsonb`, 42/42 TCK) | `jjq-jsonb` | No Yasson/Parsson runtime dependency. |
| Quarkus 4 REST, REST Client, JSON-B, Hibernate, OpenAPI, Qute | `jjq-quarkus` | See `jjq-quarkus` skill. Never mix with `quarkus-jackson`. |
| Non-Quarkus Jakarta EE (JAX-RS, JPA, Hibernate `JqValue`) | `jjq-jakarta` | Portable providers + `@JqValueColumn` (`BYTEA`). |
| Parse, query, or emit YAML (incl. multi-doc & `YamlMapper`) | `jjq-yaml` | Dependency-free native byte parser & emitter. |
| Parse, query, or emit XML (xq-style, XXE-hardened) | `jjq-xml` | Dependency-free native byte parser & emitter (no StAX/Xerces). |
| JSON Schema validation (2020-12 / draft-07) | `jjq-schema` | `JqSchema.compile(schema)` — immutable, thread-safe. |
| SQL/JSONPath or JSONata queries | `jjq-jsonpath` / `jjq-jsonata` | Compiles to `JqProgram`. |
| Keep Jackson 3 (`JsonMapper`) / fastjson2 alongside jq | `jjq-jackson` / `jjq-fastjson2` | Lazy `JsonNode`/`JSONObject` adapters + `JqValueModule`. |
| JDK 27+ SIMD acceleration for skipping, strict validation, tape | `jjq-vector` | Opt-in via `ServiceLoader`; requires `--add-modules jdk.incubator.vector`. |

## Choosing the Right `jjq-core` API

| Scenario | Best API | Why |
|---|---|---|
| Extract a few fields from a large raw `byte[]` (trusted input) | `program.apply(byte[])` or `program.applyToBytes(byte[])` | Skips unvisited subtrees directly on UTF-8 bytes without allocating a `JqValue` tree. |
| Same sparse extraction with **strict grammar/UTF-8/depth validation**, keys known unique | `program.applyStrict(byte[], ParseOptions.defaults().withDuplicatePolicy(DuplicatePolicy.TRUST_UNIQUE))` or `applyStrictToBytes(...)` | Validates entire RFC 8259 grammar, UTF-8, and depth while staying tree-free (**duplicate keys are not detected**). Static path/projection queries extract and validate in one walk (matching or beating `parseStrict` even on prose-heavy docs); iterative shapes benefit most on structurally dense docs or with `jjq-vector`. |
| Same sparse extraction on **untrusted / HTTP** input needing duplicate-key rejection | `program.applyStrict(byte[], ParseOptions.defaults())` or `JqValues.parseStrict(byte[])` | Default `DuplicatePolicy.REJECT` always builds a full strict parse so duplicate keys are rejected. |
| Run **multiple** queries on the same large JSON payload | `JqDocument doc = JqValues.parseDocument(byte[])` (or `parseDocumentStrict`) → `program.apply(doc)` | Single-pass flat `long[]` tape; lazily materializes only touched fields across queries. |
| Add/override/remove a few keys on a large tape-backed object & re-serialize | `JqObject.with(...)`, `without(...)`, `merge(...)`, or `withOverlay(...)` on `doc.toLazyJqValue()` | Tape-preserving copy-on-write overlay skips materializing untouched fields and splices raw spans directly on byte serialization. |
| Mutate heavily, diff, schema-validate, or read most fields in memory | `JqValue v = JqValues.parse(byte[])` (or `parseStrict`) | Immutable tree with deferred strings; zero-alloc VM execution via `program.apply(v)`. |
| Single-output query (`.a.b`, `[...]`, `reduce`, `{...}`) | `program.apply(input)` | Zero-allocation VM fast path — always prefer over `applyAll` for 1 result. |
| Multi-output query (`.[]`, `.a, .b`, `range(n)`) | `program.applyAll(input)` or `program.apply(input, consumer)` | Collects all outputs or streams without allocating a `List`. |
| Large **NDJSON / JSONL** stream in O(1) memory | `program.applyStreamStrict(in, opts, consumer)` / `applyStreamStrictToBytes(in, opts, out)` | Processes one JSON record at a time. |
| Large top-level **JSON array** (`[{...}, ...]`) in O(1) memory | `program.applyArrayStreamStrict(in, opts, consumer)` / `applyArrayStreamStrictToBytes(...)` | Streams array elements without buffering the whole array. |
| Serialize `JqDocument` / `JqValue` to UTF-8 bytes / stream / `Writer` | `doc.toJsonBytes()`, `JqValues.serializeToBytes(v)`, `serializeToByteOutput(v)`, `serializeTo(v, out\|writer)` | Zero-copy O(1) view for compact canonical tapes, zero-materialization walk for spaced tapes, and raw UTF-8 slice copies for deferred strings. |

## Core Patterns

```java
import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.value.*;

// 1. Compile once and share across threads (JqProgram is immutable & thread-safe)
private static final JqProgram EXTRACT = JqProgram.compile(".items[] | select(.active) | .id");
private static final JqProgram BY_USER = JqProgram.compile("[.events[] | select(.user == $u)]");

// 2. Tree-free strict extraction (grammar/UTF-8/depth checked; TRUST_UNIQUE skips duplicate-key detection;
//    use ParseOptions.defaults() to reject duplicates via a full strict parse)
ParseOptions trustUnique = ParseOptions.defaults()
        .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
JqValue id = EXTRACT.applyStrict(rawUtf8Bytes, trustUnique);

// 3. Multi-query reuse over one large document via JqDocument tape
JqDocument doc = JqValues.parseDocumentStrict(rawUtf8Bytes, ParseOptions.defaults());
JqValue first = EXTRACT.apply(doc);

// 4. Variables: create Environment per invocation (NOT thread-safe)
Environment env = new Environment();
env.setVariable("u", JqString.of("alice"));
JqValue events = BY_USER.apply(JqValues.parse(rawUtf8Bytes), env);

// 5. Pooled byte serialization (always discard on throw)
BytOutput out = JqValues.acquireByteBuffer();
try {
    events.appendToBytes(out);
} catch (Throwable t) {
    JqValues.discardByteBuffer(out);
    throw t;
}
JqValues.writeByteBuffer(out, outputStream); // or JqValues.releaseByteBuffer(out)

// 6. Pooled char serialization (AutoCloseable)
try (CharOutput charOut = CharOutput.acquire()) {
    events.appendTo(charOut);
    charOut.writeTo(writer);
}
```

## Critical Pitfalls to Avoid

1. **Do not decode `byte[]` to `String` before parsing.** Pass `byte[]` (or `(byte[], offset, length)`) directly to `JqValues.parse*`, `parseDocument*`, `JqProgram.apply*`, `JqYaml.parse`, and `JqXml.parse`.
2. **Do not mutate pooled `byte[]` arrays after `parse(byte[])` / `parseDocument(byte[])`.** Deferred `JqString` values slice into the input array until materialized. Copy first or consume before recycling.
3. **Always use `*Strict` APIs on untrusted input.** Lenient `parse`/`apply` accepts trailing tokens and relaxed duplicate keys; `parseStrict`/`applyStrict` enforces `ParseOptions` (RFC 8259, UTF-8, depth limit 10,000, duplicate-key policy, BOM/NUL/surrogate policies). Note: `applyStrict` only stays tree-free under `DuplicatePolicy.TRUST_UNIQUE` (which skips duplicate-key detection).
4. **Always discard acquired `BytOutput` on exceptions.** Never call both `discardByteBuffer` and `releaseByteBuffer`/`writeByteBuffer` on the same buffer.
5. **Never share `Environment` across threads.** `JqProgram`, `JqValue`, `JqDocument`, and `JqSchema` are thread-safe; `Environment` is mutable per-call state.
6. **`jjq-vector` requires JDK 27+ and `--add-modules jdk.incubator.vector`.** If omitted or on JDK 22–26, `jjq-core` falls back cleanly to scalar SWAR paths. Toggle at runtime with `-Djjq.vector.enabled=false`.

## Detailed Reference

For YAML (`jjq-yaml`), XML (`jjq-xml`), JSON Schema (`jjq-schema`), RFC 6902 diff/patch (`JqDiff`/`JqPatch`), JSONPath/JSONata, Jackson/fastjson2 adapters, and CLI flags, read [references/formats-and-validation.md](./references/formats-and-validation.md).
