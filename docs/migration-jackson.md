# Coming from Jackson / JSON-B to jjq-quarkus

A migration checklist in dependency order, mined from a completed
cutover. Each item: symptom if skipped, fix, how to verify. Every
behavior below is verified against the current tree; test references
are the executable version of each claim.

## 1. Jackson capability conflict

**Symptom if skipped:** build fails fast as soon as `quarkus-jackson`
is anywhere on the classpath — frequently transitively (e.g. via Roq).
The failure is loud, but finding the carrier is the actual work.

**Fix:** never both extensions at once. Find the carrier with
`mvn dependency:tree | grep -i jackson`, then either remove
`quarkus-jackson` (including `quarkus-rest-jackson` /
`quarkus-resteasy-jackson`, which depend on it) or drop `jjq-quarkus`.
Profile-split when one module genuinely needs Jackson.

**Verify:** the build error names both extensions and the remedy
(`JjqProcessor.rejectJacksonExtension`). If the build passes, there is
no Jackson on the classpath.

## 2. Annotation processor discovery

**Symptom if skipped:** an explicit `annotationProcessorPaths` block
(aesh, jmh, mapstruct, …) silently disables `jjq-mapper-processor`.
No error — generated mappings vanish and everything falls back to
reflection.

**Fix:** add the processor to the block, or drop the block. Then grep
the build log for the warn-level hint.

**Verify:** the log must NOT contain
`generated mapping %s not found, type will use reflection-based
mapping`. That line means the processor did not run for that type.

## 3. Null semantics deltas

**Symptom if skipped:** subtle behavioral drift on nullable fields —
each rule is defensible, none is discoverable.

**The pinned rules** (`JqMapperBoxedNullTest`):
- Absent keys and explicit JSON nulls bind `null` for boxed targets
  (Jackson/JSON-B parity).
- Primitives keep their zero values on absent/null.
- Round trips preserve nulls.

**Fix:** null fields are included by default; exclude them per type
with `@JqInclude(JqInclude.Include.NON_NULL)` (see `JqMapperTest`).

**Verify:** port the null-field cases of your existing Jackson tests
first — they are the cheapest migration gate. Empty-vs-null
collection binding is shape-dependent; verify it against your shapes
rather than assuming either convention.

## 4. String JSON columns

**Symptom if skipped:** confusion when a `String` column holds JSON
text and native queries keep working "by accident."

**The contract** (`JqValueFormatMapper`): `fromString` yields raw text
for `String` targets, and `toString` mirrors it — a String column
carries raw JSON text in both directions. Native queries re-parsing
that text keep working, but only because this contract exists.

**Verify:** round-trip a JSON-text column through the mapper and assert
the text is byte-identical.

## 5. Scalar collections and unmapped POJOs

**Symptom if skipped (historical):** before REST replacement mode,
homogeneous scalar containers had no writer; with no container default
the runtime fell back to `toString()` with HTTP 200 — silent garbage.
The h5m instance was `Map<String, Integer>` rendering
`{count-test=0}` as `application/json`.

**Fix:** keep the default `quarkus.jjq.rest-replacement` (on when jjq is
the only JSON REST engine; off when a JSON-B REST extension is present,
unless set to `true`). It claims plain, Jackson-annotated, and
JSON-B-annotated models, scalar collections, maps, and arrays without
requiring `@JqMapped`, so the endpoint shape no longer needs to change.
Keep `@JqMapped` on hot types to retain the generated mapping and
DirectReader fast path.

**Verify:** read the build log. The #198 endpoint report lists every
JSON endpoint as served, declined (with reason), or unverifiable —
`rest-replacement` entries are served by jjq, while
`raw-collection-element` and `unmapped-pojo` only appear when
replacement mode is explicitly disabled. Add an endpoint returning an
unhandled type and the report tells you immediately.

## 6. OpenAPI

`jjq-quarkus` registers a conditional SmallRye OpenAPI filter when
`quarkus-smallrye-openapi` is present. It reflects native `@JqName`,
`@JqIgnore`, `@JqRequired`, `@JqNaming`, `@JqType`, and `@JqKeys` (renames,
exclusions, required properties, naming strategies, and `oneOf`/
discriminator mappings) into the generated schemas. Jackson/JSON-B
annotations continue to be handled by SmallRye itself.

Applications using `jjq-mapper` without `jjq-quarkus` still need to
hand-maintain renames/polymorphism in `@Schema` annotations.

## 6b. Ecosystem codecs use jjq

`jjq-quarkus` registers a Vert.x `JsonCodec` and a Qute `ValueResolver`, so
`JsonObject.mapFrom` / `mapTo`, `Json.encode` / `decodeValue`, and Qute
template navigation all use the application's `JqMapper` without Jackson.
The Vert.x codec is JVM-only for now: Quarkus 4.0.1 substitutes
`JsonFactory.load()` in native images with an unconditional Jackson
factory, bypassing service-discovered codecs.
Jackson-dependent ecosystem extensions (`quarkus-websockets-next`,
`quarkus-redis-client`, Kafka/Messaging in Quarkus 4.0.1) still pull
`quarkus-jackson` transitively and are not yet usable with the hard
Jackson exclusion.

**Verify:** round-trip a `@JqMapped` record through
`JsonObject.mapFrom`/`mapTo` and render a nested `JqValue` in a Qute
template.

## 7. `quarkus-http-problem` capability check (interim workaround)

**Symptom if skipped:** removing both `quarkus-rest-jackson` and
`quarkus-rest-jsonb` / `quarkus-jsonb` fails the build inside
`quarkus-http-problem` 4.0.0 with `ConfigurationException: The
quarkus-http-problem extension requires a JSON provider`. Its
`ProblemProcessor.createFeature` checks `io.quarkus.jackson` and
`io.quarkus.jsonb` specifically rather than the generic `io.quarkus.json`
capability that `jjq-quarkus` declares (tracked upstream in
[quarkiverse/quarkus-http-problem#718](https://github.com/quarkiverse/quarkus-http-problem/issues/718)).

**Interim options until upstream accepts `io.quarkus.json`:**
- **JSON-B drop-in mode (default):** keep `quarkus-rest-jsonb` and leave
  `quarkus.jjq.rest-replacement` unset (auto `false`). `jjq-quarkus`
  replaces Yasson with `jjq-jsonb` (direct Vert.x buffers + build-time
  codegen), and `JsonbProblemSerializer` renders `HttpProblem` through
  `JjqJsonb`.
- **jjq REST replacement + `quarkus-rest-jsonb`:** keep `quarkus-rest-jsonb`
  solely to satisfy `quarkus-http-problem` and set
  `quarkus.jjq.rest-replacement=true` explicitly so `JjqServerMessageBody*`
  owns all application endpoints while `HttpProblem` still renders via
  `JsonbProblemSerializer` on `JjqJsonb`.
- **Engine-free REST with bare `quarkus-jsonb`:** drop `quarkus-rest-jsonb`
  and keep only `quarkus-jsonb` to satisfy `io.quarkus.jsonb`. Because no
  server REST JSON engine is present, `rest-replacement` auto-enables
  (`true`) and `JjqProcessor` registers jjq's own `JqProblemWriter`
  (`problemWriterWanted`) for `application/problem+json`, covering
  403/400/500 shapes (including validation `Violation` lists).

**Verify:** exercise 403, 400 (including a 422-style violations body), and
500 responses and verify `application/problem+json` rendering matches your
expected shape. Once upstream accepts `io.quarkus.json`, `quarkus-jsonb` /
`quarkus-rest-jsonb` can be dropped completely and `JqProblemWriter` takes
over automatically.
