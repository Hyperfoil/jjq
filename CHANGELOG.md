# Changelog

## [Unreleased] - 0.3.2

### Changes

- **Breaking**: renamed `io.hyperfoil.tools.jjq.value.BytOutput` to `ByteOutput` across all
  modules (`jjq-core`, `jjq-mapper`, `jjq-mapper-processor`, `jjq-jsonb`, `jjq-jakarta`,
  `jjq-quarkus`, `jjq-cli`, `jjq-yaml`, `jjq-xml`, `jjq-vector`, and `jjq-benchmark`) to
  match `JqValues.serializeToByteOutput` and fix the missing `e` in the class name.
- `jjq-core`: `ParseOptions.LoneSurrogatePolicy.REPLACE` now replaces lone surrogate escapes
  with `U+FFFD` in object keys as well as string values across all strict parsers (tree,
  tape/document, streaming, and `JqCursor`), applying `DuplicatePolicy` to the replaced keys
  (#337).
- `jjq-core`: reduced C2 register spilling in `BytOutput.writeJsonString` / `escapeJsonToBytes`
  and `TapeParser` (`parseObjectNoDup` / `parseObjectTrackDup` split, out-of-line duplicate
  table probing, `emitRangeChecked`, and passing local `d`/`end` to `keysEqual`) — up to
  -11.9% latency on clean 100-char string escaping and -9.8% / -5.2% on strict/lenient tape
  parsing on Temurin 27 (#340).
- `jjq-yaml`: fixed inline nested sequence parsing (`- - 'a: b'`, `- - "a: b"`, `- - k: v`)
  by checking nested `- ` / `-\t` / `-` entries before `inlineMapStart` in
  `YamlParser.parseSeqItemContent`, preserving exact inner item column widths (e.g.
  `- -   k: v`), enforcing tab-separation rejection on chained dashes, and using the inner
  dash column for bare `-` nested blocks (#338).
- `jjq-core`: fused on-demand extraction and strict validation into a single walk
  (`StrictExtractPlan` + `StrictByteValidator.validateAndExtract`) for static path chains,
  flat/nested object projections (e.g. `{model, m: .message.model, usage, mu: .message.usage}`),
  static array projections, and literals under `DuplicatePolicy.TRUST_UNIQUE` on scalar JVMs
  across `applyStrict`, `applyAllStrict`, `applyStrictToBytes`, and `applyStreamStrict` —
  cutting latency by 31–52% (1.45–2.07× faster, matching or beating `parseStrict` on
  prose-heavy 1.8 KB–1 MiB ASCII/UTF-8 payloads with ~488 B allocated vs ~983 KB) while
  keeping the `jjq-vector` SIMD fast path untouched when enabled (#341).
- `jjq-core`: enabled tree-free on-demand `applyStrict`, `applyAllStrict`,
  `applyStrictToBytes`, `applyStreamStrict`, and `applyStreamStrictToBytes` under the default
  `ParseOptions.DuplicatePolicy.REJECT` via fused SWAR key-hash duplicate detection in
  `StrictByteValidator` (register-only for 1–3 keys, flat `long[]` stack for 4–16 keys,
  depth-reused open-addressed hash table + homogeneous wide-schema hash matching for >16
  keys, declining escaped keys/duplicates to `parseStrict` for exact errors) — cutting
  allocation on 1 MiB prose payloads from ~983 KB to ~528 B (-99.95%) while beating
  `parseStrict` on latency across 300 B–1 MiB ASCII/UTF-8 payloads (#342).
- `jjq-core`: fused 8-byte SWAR escaped-string scanning (with `#161`-style escape-density
  scalar bursts and inlined canonical single-char escapes) with compact-layout canonicality
  and control-byte checking in `TapeParser.scanEscapedString`, eliminating the separate
  byte-by-byte `isCanonicalEscapedString` second pass (with a ratio-gated 32-byte SWAR
  control-byte proof for escape-heavy strict compact documents) — cutting
  `parseDocumentStrict` latency by 49–61% (1.98–2.59× faster) on 1 MiB escaped ASCII/UTF-8
  and escape-dense payloads, and cutting JSON-RPC parse + `with("id")` + serialize by 38.8%
  (2.36× faster than eager tree) with zero regression on clean strings (#343).
- `jjq-core`: replaced the 8 KB byte-reduction loop in `JqDocument.isAllPrintableAscii`
  (which failed to autovectorize on JDK 25, running at ~3.5 GB/s) with a 32-byte unrolled
  SWAR loop (~30 GB/s across JDK 22–27), and piggybacked printable-ASCII detection onto
  `Utf8.validateCheckPrintable` / `Utf8.validateNoNulCheckPrintable` during
  `TapeParser.parseStrict` so compact ASCII strict documents start `KEYS_CLEAN` and
  `docNoControl = 1` with zero extra pass — eliminating the first-serialize clean-key scan
  completely on both JDK 25 and JDK 27 (#344).
- `jjq-core`: added newline-delimited JSON Lines streaming (`JqValues.streamLines`,
  `streamLinesStrict`, `JsonStreamReader.currentLineNumber()`, `LineErrorHandler`,
  `values(LineErrorHandler)`, `documents(LineErrorHandler)`, `forEachSlice(SliceConsumer,
  LineErrorHandler)`, and `JqProgram.applyLineStream*` / `applyLineStream*ToBytes`) using
  32-byte SWAR newline framing that consumes each line before parsing so torn/damaged lines
  report their own 1-based line number and subsequent records continue cleanly; also reused
  `StrictExtractPlan.Session` / `StrictByteValidator.DupScratch` across stream records and
  enabled single-walk `DuplicatePolicy.REJECT` in `JqProgram.applyStreamReaderBytes` (cutting
  16 MiB strict two-field streaming allocation from 107.7 MB `readLine` / 57.4 MB
  `streamStrict` to 31.9 MB for `applyLineStreamStrict` and 64 KB for
  `applyLineStreamStrictToBytes`, with `streamLinesStrict` 1.55× faster than `streamStrict`)
  (#345).
- `jjq-core`: added `JsonChunkReader` — a strict, non-blocking, push-fed JSON reader
  (`strict(ParseOptions, Handler)`, `strictValidator(ParseOptions)`, `feed`, `end`, `reset`)
  for reactive event loops (Vert.x / Netty) that validates full RFC 8259 syntax, UTF-8 (via
  32-byte SWAR with 0–3 byte cross-chunk carry), `maxDepth`, `maxNumberLength`/`Scale`
  (zero-buffer incremental state), `BomPolicy`, `NulPolicy`, `LoneSurrogatePolicy`, and
  `DuplicatePolicy` (`REJECT` via flat per-open-object primitive stack + `TRUST_UNIQUE`),
  skipping string values via 8-byte SWAR / escape-density bursts / optional `jjq-vector`
  SIMD without buffering the document (#346).
- `jjq-core`: added `JsonParseException` (subclass of `IllegalArgumentException`) thrown by
  all JSON parse/validation paths (`JqValues.parse*`, `parseDocument*`, `JsonStreamReader`,
  `JsonChunkReader`, and `JsonDiagnostics.rebase`), exposing `line()`, `column()`,
  `byteOffset()`, input-free `reason()`, `expected()`, and `safeMessage()` so callers can
  log parse errors on credential-bearing payloads without leaking quoted tokens, escape
  characters, or duplicate key names while keeping `getMessage()` unchanged (#347).
- Critical parser correctness fixes across modules:
  - `jjq-vector`: fixed cross-block `delimSinceDot` carry clobbering in
    `VectorStrictValidateKernel` and `VectorTapeParseKernel` so multi-dot numbers split
    across 32B/64B SIMD block boundaries (e.g. `1.2.3`) are rejected.
  - `jjq-xml`: tracked active `Frame.kidHash` state in `XmlParser` so reused frames after
    wide elements do not leave stale hash slots that drop or corrupt duplicate child keys,
    avoiding O(M) clearing on every reset.
  - `jjq-yaml`: added `\x`/`\u`/`\U` escape decoding (with strict hex validation, bounds
    checks, surrogate/astral `appendCodePoint` handling, and real line numbers) to flow
    double-quoted scalars; rejected trailing non-comment content after single-document
    `parse()` (matching `parseAll()`); and fixed `<<` merge precedence (`putIfAbsent`) so
    explicit keys win over later `<<` merges and earlier aliases in `<<: [*a, *b]` win over
    later ones.
  - `jjq-core`: validated unpaired UTF-16 surrogates in `parseStrict(String, ParseOptions)`
    and `parseDocumentStrict(String, ParseOptions)` before UTF-8 encoding (`REJECT` throws
    `JsonParseException`, `REPLACE` emits `U+FFFD` instead of `'?'`); preserved exact
    precision and trailing-zero scale in `JqCursor.readBigDecimal()` (up to 18 digits);
    fixed O(N²) overwrite on `DuplicatePolicy.KEEP_LAST` in `parseObjectBytesGeneral`;
    rejected mid-stream BOMs across `JsonStreamReader` and `JqProgram` streaming paths
    instead of stripping into phantom `JqNull.NULL`; counted the enclosing `[` toward
    `maxDepth` in `streamArrayStrict`; and fixed `Lexer` nested string interpolation
    parenthesis stacks, ASCII-only digits / mandatory exponent digits, `\uXXXX` hex
    validation (`LexerException`), and line tracking across raw newlines in strings.
  - `jjq-mapper`: rebased record-level strict parse errors to stream-absolute coordinates
    in `streamFromJsonStrict` and `streamArrayFromJsonStrict`, honored `recordOptions()`
    (mid-stream BOM rejection and array depth) including on `partialElementFailure`
    re-validation, aligned `JqNull` streaming binding with `fromJsonStrict` (`Optional` /
    `OptionalInt` / `JqValue`), and avoided running `DirectReader` twice on lenient stream
    fallback.
- Parser security and DoS hardening across modules:
  - `jjq-core`: added a `256`-level nesting depth guard, iterative balanced folding for
    long flat `|` / `,` chains, and safe `BigDecimal` digit-length bounds in jq
    `Parser`; enforced combined object+array `maxDepth` across `JqCursor` (`beginObject`,
    `beginArray`, `skipUnknownField`) so direct readers and cyclic `@JqMapped` types cannot
    bypass depth limits; capped static `INTERN_SLOTS` key caching at `256` bytes and
    skipped interning unterminated keys; added a per-JVM randomized hash seed (and full
    middle-word hashing for keys > 24 bytes in `TapeParser`) across duplicate-key tables;
    and fixed `int`-overflow capacity doubling in `JsonChunkReader` key/duplicate buffers.
  - `jjq-yaml`: added a total expanded-entry budget alongside `maxAliasExpansion` to stop
    wide scalar-only anchor amplification bombs, and bounded `BigDecimal` construction on
    extreme exponents / digit runs.
  - `jjq-xml`: promoted `XmlParser` duplicate-attribute checks past 16 attributes to a
    reusable per-frame open-addressed hash set (fixing `O(N²)` attribute DoS) and bounded
    `BigDecimal` coercion under `XmlOptions.COERCE_NUMBERS`.
- Parser performance improvements across modules:
  - `jjq-core` & `jjq-mapper`: added pull-based zero-copy slice framing on
    `JsonStreamReader` (`nextSlice()`, `sliceBuffer()`, `sliceOffset()`, `sliceLength()`,
    `copyCurrentSlice()`), enabled zero-copy `DirectReader` and reflection direct-read
    (`ClassMapping.readDirect`) streaming in `JqMapper.streamFromJson*` /
    `streamArrayFromJson*`, and eliminated eager `copySlice()` before reflection direct
    reads in `JqMapper.fromJsonStrict(byte[], int, int, Class)`.
  - `jjq-core` & `jjq-vector`: added `JsonStringValidateKernel.findQuoteOrBackslash` so
    `StrictByteValidator`, `JsonChunkReader`, and `VectorStrictValidateKernel` resume
    scalar string validation directly at the first backslash or non-ASCII byte instead of
    rescanning from byte 0 (also accelerating continuation chunks in `JsonChunkReader`);
    kept pure string-only SIMD runs in `VectorStrictValidateKernel` unthrottled by small
    `maxNumberScale`; skipped `numberLimitViolation` byte rescans for exponent-free numbers
    in `VectorTapeParseKernel.scanStrictNumber`; and removed the redundant upfront
    `findZeroByte` scan before `tryVectorParse` under `NulPolicy.REJECT` in `TapeParser`.
  - `jjq-yaml`: tracked pending flow-entry start offset incrementally in `scanFlowNesting`,
    reducing multi-line `:`-continuation flow checks (`isPendingKeyQuoted`) from `O(N²)` to
    `O(1)`.
- `ParseOptions` resource limits (`maxStringLength`, `maxKeyLength`, `maxRecordSize`):
  - `jjq-core`: added `ParseOptions.withMaxStringLength(int)` (default `20,000,000` decoded
    UTF-8 bytes), `withMaxKeyLength(int)` (default `50,000` decoded UTF-8 bytes), and
    `withMaxRecordSize(long)` (default `-1` unlimited, opt-in byte bound) with log-safe
    `JsonParseException` reason/expected sanitization. Enforced consistently across
    `JqValues.parseStrict*`, `JqValues.parseDocumentStrict*`, `JqCursor`, `TapeParser`,
    `StrictByteValidator`, `JqProgram.applyStrict*` / `applyStreamStrict*`,
    `JsonChunkReader` (fail-fast mid-chunk with bounded `keyBuf`), and `JsonStreamReader`
    (bounding sliding-buffer growth and skipping oversized lines for `LineErrorHandler`
    recovery).
  - `jjq-vector`: added 8-arg limit-aware overloads on `JsonStrictValidateKernel` and
    `JsonTapeParseKernel` and enforced `maxStringLength` / `maxKeyLength` in
    `VectorStrictValidateKernel` and `VectorTapeParseKernel` (zero extra intra-block work
    when limits `>= STEP`).
  - `jjq-mapper`: bounded `fromJsonStrict(InputStream|Reader, ...)` reads by
    `strictParseOptions().maxRecordSize()` so oversized streams fail fast instead of
    buffering unboundedly.
- Parser API & diagnostics parity across modules:
  - `jjq-core`: added `ByteBuffer` overloads (`JqValues.parse(ByteBuffer)`,
    `parseStrict(ByteBuffer[, ParseOptions])`, `parseDocument(ByteBuffer)`,
    `parseDocumentStrict(ByteBuffer[, ParseOptions])`, and `JsonChunkReader.feed(ByteBuffer)`
    with zero-copy writable heap buffers and bounded 8 KB scratch streaming for direct/read-only
    buffers); added `JqValues.parseAllStrict` (`String`, `byte[]`, slice, `InputStream` with
    optional `ParseOptions`) and `JqValues.parseDocumentStrict(byte[], int, int)`; standardized
    `Objects.requireNonNull` / `Objects.checkFromIndexSize` across byte-slice entry points;
    and bounded duplicate-key diagnostics to 64 escaped UTF-8/UTF-16 characters without
    splitting multi-byte code points (`JsonDiagnostics.formatDuplicateKey*`).
  - `jjq-mapper`: added `streamLinesFromJson*` / `streamLinesFromJsonStrict*` (`Class`, `Type`,
    `TypeToken`, optional `ParseOptions`, optional `JsonStreamReader.LineErrorHandler`
    damaged-line recovery); added per-call `ParseOptions` overloads on `fromJsonStrict` across
    `String`, `byte[]`, slice, `ByteBuffer`, `InputStream`, and `Reader`; added `ByteBuffer`
    `fromJson` / `fromJsonStrict` overloads; aligned `fromJsonStrict(String|Reader, ...)`
    unpaired UTF-16 surrogate validation with `JqValues.parseStrict`; and added fail-fast
    `maxRecordSize` and null checks on slice entry points.
  - `jjq-yaml` & `jjq-xml`: added log-safe `safeMessage()` parity on `JqYamlException`,
    `YamlParseException`, and `JqXmlException` (omitting key names, anchor names, tag handles,
    escaped characters, element/attribute names, namespace prefixes, and encodings while
    retaining line/column locations).
- `jjq-core` & `jjq-vector`: added `JqDocument.TAG_NUMBER_CANON` (shifting `TAG_NUMBER`..
  `TAG_LONG_RANGE` up by one, preserving `skip()`'s single `>= TAG_OBJECT` check) and
  unified single-pass canonical number scanning in `TapeParser` (`scanNumberLenient` /
  `scanNumberStrict`) and `VectorTapeParseKernel` so `appendTapeObjectToBytes`,
  `appendTapeArrayToBytes`, `appendTapeScalarToBytes`, and `appendRangeToBytes` copy
  canonical numbers verbatim without rescanning digits (removing `isCanonicalNumber` /
  `isCanonicalNumberMulti`, while keeping `TapeNavigator`'s primitive `long` `add` fast path
  and compact span anchoring intact) — cutting non-compact `jsonb`-spaced serialization
  latency by 32.7–37.0% on numeric payloads (-13.5% on 14 MB production uploads, -5.5% on
  `twitter.json`), speeding up non-compact numeric parsing by 3.7–4.5%, and cutting
  end-to-end parse+serialize latency by 16.0–17.2% on Temurin 27 (#348).
- `jjq-core`: hoisted the loop-invariant ASCII check and length check ahead of key scanning in
  `JqObject.findTapeKeyIdxLinear` / `findTapeOrdinalLinear` (with a single `tape[i]` load and
  `JqDocument.skip(tape, i + 1)` advance for `TAG_STRING_CLEAN` entries) and fused the ASCII
  and byte-comparison passes after `klen > len` rejection in `tapeKeyEquals` — cutting lazy
  tape `JqObject` lookup latency by 60.8–83.8% (2.55–6.17× faster on 12-field linear lookups
  and h5m-style object scans, and -15.6% on 64-field indexed `get`) on Temurin 27 (#349).
- `jjq-core`: eliminated C2 register spilling in `JqDocument.appendTapeObjectToBytes` by
  extracting `appendShortScalarFields` (call-free `LONG_NATIVE` loop with packed `,`/`:`/literal
  stores widened to 45 B keys and 55 B values) and `appendCleanScalarFields`, and added a
  loop-free single-space `skipInternalWs` fast path in `TapeParser` — cutting `jsonb`-spaced
  1 MB numeric serialization by 24.8%, 14 MB `jsonb`-spaced serialization by 13.4% (~12%
  end-to-end parse+serialize), and pretty `twitter.json` serialization by 4.0% on Temurin 27
  (#350, #369).
- Byte-direct codecs and number/string micro-optimizations across `jjq-core`, `jjq-mapper`,
  `jjq-mapper-processor`, `jjq-jsonb`, and `jjq-quarkus`:
  - Direct `BigDecimal` / `BigInteger` byte writer (`ByteOutput.writeBigDecimal`,
    `writeJavaBigDecimal`, `writeBigInteger`) with 0-alloc `intCompact` extraction for compact
    values and cached `10^(18·2^k)` recursive splitting — 1.55–2.29× faster `BigDecimal`
    (0 B/op compact), 1.29–1.31× faster `BigInteger`, and 1.82× faster mapped records
    (352 → 0 B/op) (#351).
  - Direct-to-`byte[]` `double`/`float` formatting via `FloatDecimalBytes` (XJB / optimized
    Schubfach, reverse-Clinger fast path, `jeaiii` paired digits, `Math.unsignedMultiplyHigh`)
    with exact JDK 19+ / JSON-B byte parity — 1.91–3.24× faster doubles and 2.66–6.38× faster
    floats at 0 B/op (#352).
  - Zero-allocation byte-direct `UUID` and `java.time.*` codecs (`TemporalUuidBytes`,
    `JqCursor.readUuid`/`readInstant`/`readLocalDate`/`readLocalTime`/`readLocalDateTime`/
    `readOffsetDateTime`/`readZonedDateTime`/`readDuration`, and matching `ByteOutput.write*`)
    with SWAR decoders, Hinnant civil-date arithmetic, and quarter-hour `ZoneOffset` / byte-keyed
    `ZoneId` caches (#353).
  - Hybrid byte-direct RFC 4648 Base64 codecs (`Base64Bytes`, `ByteOutput.writeBase64(byte[]|
    ByteBuffer)`, `JqCursor.readBase64()`) combining in-place LUT / pre-shifted `DEC0..DEC3`
    tables for small payloads with virtual-thread-safe `HybridPool` L1d chunks delegating to
    JDK AVX2/AVX-512 `Base64` intrinsics for medium/large payloads, plus outlined
    `decodeBytesChunked` for AOT (-10.2% at 64 B / -8.0% at 512 B on GraalVM CE 25 Native
    Image) (#354).
  - Moderate Path `double` parser (`DoubleParseBytes` + widened Clinger/slop scaling in
    `JqCursor.readDouble()`) eliminating `DirectReader` fallbacks on 16–17 digit doubles and
    scientific notation, plus an exact `BigDecimal.valueOf(long, int)` fast path in
    `parseDecimalOrExpBytes` for ≤18-digit literals (#355).
  - Four-tier byte-direct `BigDecimal`/`BigInteger` parser (`BigNumberBytes` with 8-byte SWAR
    digit scanning across 1–18 `long`, 19–36 128-bit `Math.multiplyHigh`, 37–308 pooled
    base-2^64, and >308 O(n^1.5) divide-and-conquer) wired into `JqCursor.readBigDecimal()` /
    `readBigInteger()`, `DirectReader.readBigInteger()`, `parseDecimalOrExpBytes()`, and
    `JqNumber.decimalFromDeferred()` while preserving wide scales in `JqNumber.ofDecimal()`
    (#356).
  - Forward modular `jeaiii` integer formatting in `ByteOutput.writeInt` / `writeLong` with
    `<325 B` range helpers and 8-digit `Math.multiplyHigh` chunking (preserving exact-fit
    `ByteOutput.forExactSize`), wired across mapper and JSON-B codegen (#357).
  - 4-digit SWAR integer/fractional scanning (`SwarUtil.loadIntLE` / `isFourDigitsDec` /
    `parseFourDigitsDec`) in `JqCursor.scanInteger` and `readDouble`, fused `ByteOutput`
    `escapeWindow`/`writeSegmentChars` with `ESCAPE_PAIRS_LE`/`CTRL_HEX_PAIRS_LE` tables, and
    `SHORT_LE`/`INT_LE` packed UTF-8 stores (#358).
- GraalVM & Native Image optimizations out of the box:
  - `jjq-core`: gated `ByteOutput`'s FFM `MemorySegment` clean-ASCII SWAR scan off under
    GraalVM Native Image (`org.graalvm.nativeimage.imagecode != null`), switching native builds
    to 4-char `char[]`-packed SWAR (`scanCleanAsciiSwarChars`, 20.6–30.2× faster at 128–2048
    chars on Native Image while lowering `CLEAN_SWAR_MIN` to 32 and keeping FFM SWAR on JVM /
    GraalVM JIT) (#359); shipped
    `META-INF/native-image/io.hyperfoil.tools/jjq-core/native-image.properties` to build-time
    initialize `ByteOutput` plus 25 stateless `VarHandle`, lookup-table, singleton, and
    optional Vector-SPI classes (~2.1 MiB smaller standalone binaries, 6.3× faster 38-digit
    `BigDecimal` parsing, -33% `Instant` byte write) while isolating `JqValues$DupHashSeed` as
    runtime-initialized (`--initialize-at-run-time`) for per-process anti-hash-flooding
    randomization.
  - `jjq-quarkus`: registered `JqValues$DupHashSeed` via `RuntimeInitializedClassBuildItem` and
    trimmed redundant `ReflectiveClassBuildItem` registrations when no runtime escape hatch can
    disable fast paths — skipping verified zero-reflection `@JqMapped` records, compiled
    `_EnumBinding` enums, and baked `@JqKeys` interfaces, narrowing `@JqType`/`@JsonTypeInfo`/
    `@JsonbTypeInfo` interfaces to class metadata only, plain unannotated enums to a single
    `values()` `ReflectiveMethodBuildItem`, JSON-B provider reflection to the two
    `ServiceLoader` classes' constructors (dropping `JjqJsonbBridge` et al.), and Hibernate
    `JqValue*` descriptors to constructors only.
  - `jjq-mapper-processor`: automatically emits deterministic, collision-free
    `META-INF/native-image/io.hyperfoil.tools/jjq-mapper-<slug>/reachability-metadata.json`
    (mapping constructors, exact private/inherited POJO field handles, minimal enum members,
    polymorphic base metadata, and reflection-only fallbacks) conditioned on `JqMapper` /
    `*_JqMapping` so standalone non-Quarkus GraalVM Native Image builds work out of the box
    with `JqMapper.create()` (configurable via `-Ajjq.nativeImage.metadata=false` and
    `-Ajjq.nativeImage.metadataPath=...`).
- `jjq-core` jq engine correctness:
  - Scoped trailing `?` in `Parser.parseDot` / `parsePostfix` per postfix step (`.field?`,
    `."key"?`, `[]?`, `[idx]?`, `[from:to]?`) across `Evaluator`, `OnDemandPlan`, `Compiler`,
    `BytePathPlan`, `StrictExtractPlan`, and `del/1` so a non-object element in `.[]?.a?` no
    longer aborts remaining items (#367).
  - Fixed VM `Compiler` `IfExpr.elifs()` analysis (plus `AlternativeExpr` / `IndexExpr`
    generator detection) and allocated fresh scoped `varSlots` per `VariableBindExpr` and
    `ReduceExpr` to prevent shadowed-variable and nested `reduce` accumulator clobbering.
- `jjq-jsonpath` correctness & audit fixes:
  - Parenthesized `starts with`, `like_regex`, and `is unknown` pipelines inside boolean
    filters (with `type == "string"` guard on `starts with`) and isolated LAX nested-field
    chains inside `select(...)` (#361).
  - Skipped LAX root auto-wrapping for quoted object-key lookups (`.["k"]`) while aligning
    quoted/mixed key chains and `._ident` error suppression (#362).
  - Accepted SQL/JSONPath keywords as `.member` names and `.method()` calls inside filters
    (#363); fixed LAX object wildcard `.*` and restricted `[*].*` collapsing to STRICT (#364);
    rewrote `exists()` with type-guarded `has(...)` for simple paths and `try ... catch empty`
    for complex expressions (#365); preserved boolean `false` in `convertArray()` via
    `select(. != null)` (#366); and fixed lexer `\x`/`\u`/`\u{...}` escapes, chained `!`,
    bracket `$var`/`@`/`(...)`/`%`/`[last - N to last - M]` expressions, parenthesized
    paths/methods, unary `+`, malformed `like_regex` validation, and `\"` handling in
    `rejectDeepPaths()` (#368).
- `jjq-jsonata` audit fixes:
  - Replaced HOF lambda AST rewriting with native jq `as-$param` bindings for
    `$map`/`$filter`/`$reduce`/`$each` and failed fast on unimplemented `$formatNumber`/
    `$shuffle` stubs (#370); fixed multi-step path parenthesization, `false` preservation
    (`select(. != null)`), deep path auto-mapping, wildcards/descendants/predicates, and
    block/assignment codegen (#371); fixed `~>` chaining, outer-scope multi-arg bindings, and
    built-ins (`$not`, `$type`, `$boolean`, `$keys`, `$exists`, `$formatBase`, `$replace`,
    `$pad`, `$substring*`, `$split`, `$round`, `$power`, `$sqrt`, `&`, `in`) (#372); fixed
    `[0..9]` range lexing, non-ASCII field quoting, `//` lexing, and malformed `\uXXXX` errors
    (#373); added dynamic object constructor keys, separated grouping (`path{k: v}`) from
    mapping (`path.{k: v}`), enforced `MAX_PARSE_DEPTH = 256`, added `/* ... */` comments,
    empty blocks, unary `+`, keyword fields, `.[...]`/`.{...}`/`[]` steps, control-char
    escaping, and Unicode code-point semantics for `$length`/`$substring`/`$pad` (#374); and
    fixed conformance harness bindings and null/undefined assertions (conformance pass rate
    460 → 589/1219, 0 translated-jq compile failures) (#375).
- `jjq-benchmark`: added `MixedCorpusBenchmark` and `MixedCorpusGenerator` cycling across 512
  distinct RFC 8259-valid documents spanning 8 archetypes (`warm` 7.5 MiB, `cold` 210 MiB > L3,
  and opt-in `single` control) to detect branch-predictor, C2 MDO, and L3 cache overfitting
  hidden by single-file benchmarks.
- Build & test performance: sped up full `mvn clean verify` from `2m 34s` to `1m 14s` serial
  (`~53–59 s` with `-T 1C`), with `jjq-quarkus-deployment` dropping from `74.0 s` to `18–21 s`
  — decoupled `EnumWireSerializationTest` from extending `JqMapperProcessorTest` (avoiding
  re-running 167 superclass javac tests), enabled method-level JUnit 5 parallelism in
  `jjq-core`, `jjq-mapper-processor`, and `jjq-cli`, tuned `jjq-quarkus/deployment` Surefire
  (`forkCount=0.5C`, `reuseForks=true`, `quarkus.http.test-port=0`, DevServices disabled,
  `-XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2`), and disabled Hibernate ORM by default
  in deployment tests with per-test opt-in on the 4 Hibernate entity tests.
- `jjq-core`: mixed-corpus microarchitectural optimizations driven by `instructive` profiling
  on Temurin 27 (`AMD Ryzen 7 7800X3D`, `znver4`) (#376):
  - Loop-free SWAR `1..7`-digit number scanner in `TapeParser.scanNumberLenient` /
    `scanNumberFast` (`SwarUtil.nonDigitMask`), eliminating loop-carried stack spills
    (`parse_document_lenient` `warm`: `12.22 → 11.41 µs`, -6.6%; `scanNumber` share `23.4% → 16.6%`,
    zero spills).
  - Removed the `INTERN_SLOTS` probe on `findJsonKeySlot` misses, added a single-reservation
    `ByteOutput.writeJsonKey` path, and removed the memory-carried `ByteOutput.pos` chain in
    `JqObject.appendUncachedToBytes` — cutting `MixedCorpusBenchmark.serialize_eager_bytes`
    (`warm`) by ~18% (`20.80 → 17.05 µs`, 1.58× faster than Jackson 3).
  - Eliminated 14 stack spills / 46 reloads in `JqDocument.appendCleanScalarFields` and kept
    `appendShortScalarFields` spill-free at IPC `6.00` (-8.9% to -16.2% on 14 MB
    `jsonb`-spaced serialization).
  - Eliminated C2 `NodeCountInliningCutoff` and register spills in
    `TapeParser$Builder.parseObjectTrackDup` by factoring shared `loadLong` loads in
    `keyMatches`/`keysEqual`/`keyFingerprint`, keeping `keyMatches`/`keysEqual` below
    `FreqInlineSize` (`<325 B`) via `bytesEqualLong`, and extracting call-free `findFpIndex`
    (4× unrolled, zero spills; `parse_document_strict` `warm`: `19.52 → 17.46 µs`, -10.6%,
    IPC `6.00`).
  - Replaced scalar digit loops in `JqValues.parseNumberBytes` and `parseDecimalOrExpBytes`
    with loop-free SWAR parsing (`SwarUtil.parseEightDigitsDec`, borrow-free
    `parseLeadingDigits`, `<325 B` `parseNumberBytes`, `parseNearEofNumberBytes` for
    `e - p < 8`, out-of-line `>325 B` `parseWideNumberBytes`, and 5-register-arg SWAR
    `parseDecimalBytes` + out-of-line `finishExpDecimal`) — eliminating `LowIpc`
    (`1.76 → 6.00`) in `parseValueBytes` / `appendTapeToBytes` and all register spills in
    decimal parsing (`parse_eager_lenient warm` -6.1%, `parse_eager_strict warm` -7.1%,
    `numbers-1mb.json` -3.5%, `strictFloat100` -19.7%, `strictEdge` -11.9%).
  - Extracted call-free `ByteOutput.escapeWindowLoop` (`final byte[] dst`, 128-entry
    `ESCAPE_PAIRS_LE`, BMP-first UTF-8, out-of-line `escapeWindowGrow`) and
    `JqString.unescapeJsonBytesLoop` (guarded 8-byte SWAR ASCII-no-backslash run, zero
    `rawUnits`/per-byte capacity checks when `chars.length >= length`), outlined Unicode
    decoding in `unescapeJsonChars`, and unrolled probe 0 in `JqValues.internLongKeyMiss`
    (`>325 B`) with out-of-line `insertLongKey`/`insertShortKey` (`ISO_8859_1` ASCII fast
    path) — cutting `JsonStringDecodeBenchmark` by -22.0% (`asciiEscaped`) / -9.4%
    (`mixedEscaped`), `JqEscapeBenchmark` by -4.0% to -4.6%, `KeyInternBenchmark` by -0.5% to
    -2.5%, and bringing `MixedCorpusBenchmark.serialize_document_lazyRoot_bytes` to `8.66 µs`
    (`warm`, 3.12× faster than Jackson 3) / `9.17 µs` (`cold`, 4.00× faster than Jackson 3).
- `jjq-core`: follow-up mixed-corpus microarchitectural optimizations driven by post-`#376`
  `instructive` profiling on Temurin 27 (`AMD Ryzen 7 7800X3D`, `znver4`) (#377):
  - Classified wide canonical integers (>21 digits, ≤20 trailing zeros) and wide canonical
    decimals (>20 fractional digits, `adjusted >= -6`) as `TAG_NUMBER_CANON` in `TapeParser`
    (eliminating `JqDocument` `BigDecimal` parse + re-serialize round-trips), guarded
    `BigDecimal.stripTrailingZeros()` in `JqNumber.ofDecimal` (`signum`, 1..19 integer-digit
    range, `unscaled.getLowestSetBit() >= scale`, plus `ofParsedNonIntegralDecimal`), and
    replaced 64..120-bit `BigInteger.divideAndRemainder(10^18)` in `ByteOutput` with exact
    3-step signed-`long` divisions by `5^18` (multiply-shift) (`serialize_eager_bytes` -5.3% to
    -6.3%, `parse_eager_lenient` -3.9%).
  - Eliminated all `RegisterSpill` findings in `JqObject.appendToBytes` (outlined
    `appendNonArrayToBytes`, single `appendWithKeyPrefixes` / `appendValueBytes` sites,
    unaligned `LONG_LE` `ByteOutput.writeKeySlice` for ≤32 B `KeyPrefixes`, and
    `writeOpenCommaKey`), and replaced `InternSlot.jsonKeyBytes` with inline `strHash` +
    direct `commaJsonKeyBytes` construction.
  - Eliminated per-element `raw` checks, duplicate `appendValueBytes` trees, and `(JqValue)`
    interface `popcnt` checkcasts in `JqArray.appendToBytes` (13,048 B → 896 B, dispatching
    concrete `final` subtypes directly from `Object`), and outlined cold metadata + bypassed
    dead `(double)(long) d == d` / redundant `Double.isFinite` checks in
    `JqNumber.appendToBytes` via `FloatDecimalBytes.writeJqFractionalOrLargeDouble`
    (`serialize_eager_bytes warm`: `15.68 → 14.72 µs`, -6.1%; `serialize_eager_string warm`:
    `25.24 → 24.23 µs`, -4.0%).
  - Eliminated all `RegisterSpill` findings in `Utf8.validateCheckPrintable` / `validateMixed`
    by keeping `validateMixed` / `validateNoNulMixed` above C2 `FreqInlineSize` (>325 B) with
    a non-ASCII-first inner loop, `tzcnt`-resolved ASCII runs, signed-byte continuation/lead
    comparisons, and a first-8-byte printable pre-check for pretty-printed inputs (`Utf8Probe`
    12/12 paired wins: -3.0% to -10.5%; `validateMixed` IPC `6.00`; `parse_document_strict`
    faster in 2/2 paired rounds).
  - Eliminated all `RegisterSpill` findings and C2 RCE tail-loop bloat in
    `JqString.unescapeJsonBytesLoop` via loop-free `4/2/1` SWAR-hit unpacking, dropping the
    inner `<8`-byte tail loop, fusing single-load UTF-8 validation + decoding into a tight
    multi-byte loop, and adding a consecutive-escape loop (`unescapeJsonBytesLoop` #3 8.6% /
    IPC `3.48` → #7 5.7% / IPC `5.99`, 0 spills; paired `JsonStringDecodeBenchmark`:
    `asciiEscaped` -7.6%, `mixedEscaped` -8.6%, `cursorMixedEscaped` -7.1%;
    `serialize_document_lazyRoot_bytes warm` `6.03 → 5.99 µs` in 3/3 paired rounds).
- `jjq-vector` / `jjq-core`: extended SIMD parsing beyond compact ASCII and closed remaining
  scalar tape, strict-validation, serialization, and cursor gaps on Temurin 27
  (`AMD Ryzen 7 7800X3D`, AVX-512) (#378, #381):
  - Added two-stage AVX-512/AVX2 structural tape parser (`SimdStructuralTapeParser` with
    pure-`ByteVector` Keiser-Lemire UTF-8 validation, two-pass L1-resident Pass 1A/1B
    classification + bit extraction, and call-free Stage 2 fast runs) handling arbitrary
    pretty-printed, escaped, and non-ASCII UTF-8 JSON (`twitter.json` StrictTU `2.91 GB/s`,
    StrictREJ `-35%` vs scalar; `MixedCorpusBenchmark.parse_document_strict` `-8.5%` to
    `-11.8%` vs scalar).
  - Added zero-allocation two-stage SIMD strict JSON validator (`SimdStructuralValidator`
    using a sentinel-bit `long containerMask` stack and profile-isolated number helpers),
    accelerating `strictValidate` and `applyStrict` across pretty-printed, UTF-8, and
    compact inputs (`twitter.json` `173 µs` / `3.65 GB/s`, `wide-1mb.json` `364 µs` /
    `2.88 GB/s`, `flat-1mb.json` `507 µs` / `2.07 GB/s`).
  - Added `JqValues.minify` (`byte[]`, slice, in-place, `ByteOutput`) backed by an AVX-512
    `ByteVector.compress` (`vpcompressb`) kernel (`VectorMinifyKernel`, `20.6–26.5 GB/s`)
    and pooled-scratch passthrough for `JqDocument.toJsonBytes` / `toJsonString` / `writeTo`
    on unmodified non-compact documents (`twitter.json` `doc.toJsonBytes()` `220 → 51.3 µs`,
    `4.3×` faster).
  - Classified canonical escaped strings as `TAG_STRING_ESC_CANON` (`4`) in a contiguous
    low verbatim-copy tag band (`0..5`) with `JqString.FLAG_CANONICAL_ESCAPES`, passing
    canonical escaped strings verbatim from tape and materialized trees without decode +
    re-escape (`twitter.json` scalar tape walk `-43%` to `-48%`, `.statuses` subtree `-48%`,
    `MixedCorpus` `lazySer`/`toJsonB` `-16%` to `-19%`).
  - Accelerated strict `DuplicatePolicy.REJECT` verification in `TapeParser$TapeUniqueVerifier`
    via `hasMultiKeyObject` skip, branchless AVX-512/AVX2 `matchFlatExempt` / `matchNonFlatExempt`
    (`-1L >>> -len` masked compares), 4-way per-depth exempt caches, 50%-load `int[]`
    `verifyFlatHash32Clean` + `wymix`, and a unified direct-recursive `verifyContainer`
    hub (`production-14mb` REJ overhead `-58%` / `3.94 GB/s`, `wide-1mb` `-60%`,
    `twitter.json` `-31%`).
  - Eliminated all `RegisterSpill` findings in `JqDocument.appendShortScalarFields` via
    key-committed `~i` slow-value handoff and `appendTapeFieldSlow(sep=0)` (IPC `5.98–6.00`;
    `h5m-walk` `-8.4%` to `-10.4%`, `twitter-sub` `-3.0%` to `-3.8%`, `mc-walk` `-0.9%` to
    `-3.7%`) (#381).
  - Removed the 32-field and 32-depth caps in `JqCursor.skipUnknownField()` and
    `skipStrictObject()`, bypassed tracking with zero allocation under `TRUST_UNIQUE` /
    `KEEP_LAST`, and added per-depth `ExemptShape` caches with `ownerKnown` guards, O(1)
    collapsed parent-prefix pivots, single-loop `skipStrictObject`, inline exponent-free
    `skipStrictNumber` limit checks, and cursor-private SWAR `skipWsCursor`
    (`JqMapper.fromJsonStrict(twitter.json)` sparse 2/38 `user` + 1/25 `status`: `466.4 →
    359.9 µs` `-22.8%`, allocation `419 KB → 32.9 KB` `-92.1%`; `cursor-twitter` `341 µs`
    REJ / `338 µs` TU; `cursor-wide` 47,413 keys `819 µs` TU vs fallback).
- `jjq-core`: eliminated register spilling, `FailedCheck` whitespace guards, and
  `scanNumberFast` call overhead in scalar `TapeParser` driven by `h5m` `instructive`
  profiles on Temurin 27 (`AMD Ryzen 7 7800X3D`, `znver4`) (#379, #380):
  - Replaced `applyPattern` in `scanCleanString` / `scanCleanKey` with constant-sharing
    haszero SWAR (8 ops / 11 ops via `(word - 0x20..) | word`), precomputed
    `effMaxKeyLen` / `effMaxStringLen` for single-compare `packRange` emission, inlined
    single-space `jsonb::text` handling, outlined cold error/escape/separator helpers, and
    removed redundant `skipInternalWs` and strict post-comma checks across `parseObjectNoDup`,
    `parseObjectTrackDup`, and `parseArray` (0 `FailedCheck` / 0 `RegisterSpill` findings on
    `h5m-jsonb-text`; `h5m` lenient `-12.1%`, TU `-18.0%`, REJ `-7.8%`; `twitter-jsonb`
    `-9.1%`; `flat-1mb` `-20.1%`) (#379).
  - Passed the already-loaded first byte into `scanNumberFast` with a single `first > '0'`
    positive-digit branch, split fractions (`scanFracFast`, 179 B, single shift for
    `lastFrac` + `next`) and negatives (`scanNegNumberFast`, 236 B) to shrink
    `scanNumberFast` from 416 B to 235 B (`< 325 B` C2 `FreqInlineSize`) while handling
    1..16-digit integers inline, and emitted canonical numbers directly via `packRange` —
    inlining `scanNumberFast` cleanly into container loops (30.3% → 0% separate samples,
    0 `RegisterSpill` findings, IPC `5.08–5.79`; `numbers-1mb` `-20.5%` lenient / `-26.3%`
    TU, `wide-1mb` `-15.1%`, unpredictable 1–12-digit numbers `-13.6%` to `-17.6%`) (#380).
- `jjq-core`: reduced SWAR constant pressure in `TapeParser` key/string scanning and
  eliminated register spilling and per-byte `String` reloads in lazy `JqObject.findTapeKeyIdx`
  lookups (#382):
  - Dropped redundant `& ~q` / `& ~b` terms in `TapeParser.scanCleanKey` (9 ops / 5 constants
    vs 13 ops / 8 `movabs`, cutting 8-byte key scanning from 38 insns / 8 cycles to 29 insns
    / 6 cycles, `-25%` cycles/word) and factored a single `& ~word` in `scanCleanString` and
    `scanEscapedCanon*` (7 `movabs` → 4 via BMI1 `andn`) — improving `h5m-jsonb` parse by
    `-5.5%`, `twitter-jsonb` and long-key `jsonb` parse by `-8.6%`, and `twitter.json` parse
    by `-5.9%`.
  - Added a dedicated `JqDocument.keysAscii` flag (distinct from UTF-8 `KEYS_CLEAN`),
    converted `JqObject.findTapeKeyIdx` / `findTapeOrdinal` helpers to `static` (removing
    `this` from C2 uncommon-trap debug state), unified the linear call site while outlining
    wide-object (`> 32` keys) hash lookup to `findTapeKeyIdxIndexedCold` /
    `findTapeOrdinalIndexedCold`, and introduced a call-free `findTapeKeyIdxCleanAscii` loop
    with endpoint-first `asciiTailEqual` (0 calls in loop, 0 13-local spills, 0 per-byte
    `String` header/coder reloads; lazy lookups `-25.0%` on `h5m`, `-34.3%` on 22–30 B keys,
    `-12.9%` on warm Twitter; standalone `-XX:CompileCommand=dontinline` `-22.7%` to `-29.1%`).
- `jjq-core`: eliminated `BuiltinRegistry.get` string allocation, `VirtualMachine` →
  `Evaluator` per-call `ArrayList`/`Object[10]`/lambda allocations, and tree-walker fallbacks
  for common filter builtins (#383):
  - Indexed arities `0..3` in `BuiltinRegistry.byArity[]` (zero `String` concatenation or
    rehashing, `null`-name guard, monotonic `version()` for VM call-cache invalidation) and
    added a `singleFunction` fast slot + lazy `variables` map in `Environment` (`regGet`
    `-78.5%`, 4.7× faster).
  - Replaced per-call `Evaluator.eval(...)` list allocation in `VirtualMachine.evalSubExpr` /
    `CALL_FUNC` with reusable `subExprFirst`/`subExprExtra`/`subExprCollector` plus a per-VM
    version-validated `resolvedCalls[]` builtin cache, added `ExprEvaluator.evalFirst` with
    zero-alloc `tryEvalLeaf` fast paths and `Evaluator.ResultCollector`, and added
    literal/streaming fast paths in hot builtins (`callBuiltin` `-48.3%`, `evalAst` `-48.0%`).
  - Added native `BUILTIN_HAS`, `BUILTIN_STARTSWITH`, and `BUILTIN_ENDSWITH` opcodes,
    zero-allocation deferred ASCII `JqString.startsWith`/`endsWith`, stack-piped `PipeExpr`
    (avoiding `SET_INPUT` on `.a.b`, 0-arg inlined builtins, and literal-arg
    `has`/`startswith`/`endswith`), slot-saved `select(cond)` for input-modifying conditions,
    and right-associative pipe flattening in `COLLECT_SELECT_ITERATE` / `COLLECT_ITERATE`
    (`selPipe` `-74.4%`, `selHas` `-64.6%` tape / `-74.6%` eager, `selMod` `-46.4%`,
    `selStream` `-57.9%`, `h5mMix` `-43.7%`, `twitter.json` 5-query suite `-20.2%`;
    `instructive` `profile-eval` throughput `+107.4%` with `Evaluator.evalFuncCall`,
    `Evaluator$$Lambda.accept`, and `ArrayList$Itr.next` eliminated from Top 20).
- `jjq-core`: eliminated stack spills in `JqObject` multi-key tape resolution and added
  direct `findTapeKeyIdx` fast paths for single-key `with`/`without` on tape objects (#384):
  - Routed single-key `with(key, value)`, `without(key)`, and single-key `withOverlay(...)`
    on plain and overlaid tape objects through `findTapeKeyIdx(key, c)` (`withOnPlainTape`,
    `withoutOnPlainTape`, `withOnOverlaidTape`, `withoutOnOverlaidTape`), avoiding temporary
    wrapper arrays, `Arrays.fill`, `sortEditsByBaseKeyIdx`, and upfront `isAscii` checks,
    and making absent-key `without(key)` zero-allocation while sharing immutable unchanged
    `TapeOverlay` arrays (18-key `with(new)` `-38.5%`, `with(existing)` `-67.6%`,
    `with().with()` `-62.1%`, `without(present)` `-63.6%`, `without(absent)` `-71.9%`;
    127-key cold `with(new)` `-54.0%`, `with().with()` `-37.2%`).
  - Split `resolveKeysOnTape` into separate `static` entry points (`resolveSingleKeysOnTape`,
    `resolveTwoKeysOnTape`, `resolveDualKeysOnTape`) with out-of-line indexed and slow paths
    so C2 does not merge all scan loops into a single spilling mega-method, and added
    call-free `resolveTwoCleanAscii`, `resolveSingleCleanAscii`, and `resolveDualCleanAscii`
    with fused `-1` initialization, bit-63 length folding (`Math.min(len, 63)`), `keysAscii`
    fast gating outside the `lenMask` loop, and exact `char == byte` `matchCleanKey` checks
    (18-key `withOverlay(2)` `-52.1%`, `withOverlay(5)` `-27.4%`, `merge(4)` `-32.8%`;
    127-key `withOverlay(2)` `-65.9%`, `withOverlay(5)` `-46.6%`, `withOverlay(5u, 1r)`
    `-37.1%`; `instructive` `profile-resolve` `+38.6%` and `profile-multi` `+22.9%` with
    0 stack spills in `resolveTwoCleanAscii` and `withOverlayOnPlainTape`).
- `jjq-core` / `jjq-vector`: replaced static `length >>> 4` initial tape sizing with a
  3-tier adaptive SWAR structural-density estimator in `TapeParser`, `VectorTapeParseKernel`,
  and `SimdStructuralTapeParser` (#385):
  - Counts `,`, `:`, `[`, `{` (folding `[` / `{` via `| 0x20`) with a strictly carry-free
    SWAR idiom (`((x & 0x7F..) + 0x7F..) | x`, preventing `,-` borrow contamination in
    negative numeric arrays): `< 2 KiB` uses static `(length >>> 3) + (length >>> 4) + 8`,
    `2..32 KiB` probes a single contiguous 1 KiB prefix (`* 1.25`, clamped `[>>>4, >>>2]`,
    avoiding cold-DRAM strided misses on multi-document corpora), and `>= 32 KiB` probes
    8 × 128 B strided windows (`* 1.25`, clamped `[>>>5, >>>2]`).
  - Paired 3-round A/B across 29 workloads (300 B to 14 MB + `MixedCorpus` warm/cold,
    Temurin 27+35): `-4.39%` latency geomean and `-12.96%` allocation geomean (`h5m-len`
    `-5.6%` / `-23.8%` alloc, `flt1m` `-6.4%`, `nst1m` `-5.7%`, `str1m` `-9.0%`, `wid1m`
    `-7.3%`, `mixed-cold-len` `-2.0%`, `twitter` `-0.7%` / `-6.2%` alloc, `prod14m` flat);
    `instructive` eliminates `Arrays.copyOf([JI)[J` (`1.1%` Tier 3 C1 → `0`), cuts
    native/GC samples `-26%`, and increases mixed parse throughput `+5.2%`.
- `jjq-core` / `jjq-vector`: tuned mode- and density-aware SIMD tape parser routing in
  `VectorTapeParseKernel` so `jjq-vector` matches or beats scalar `TapeParser` across dense
  short-token payloads and lenient UTF-8/escaped inputs without losing SIMD gains:
  - Added a backwards-compatible `JsonTapeParseKernel.parse(..., boolean strict, boolean
    verifyUnique)` overload; tightened `ROUTE_COMPACT_KV` to `openCount <= 2` (declining
    small-object arrays `numbers-*` / `strings-*` by `-17%` to `-20%` while keeping
    `production-upload-14mb` at `4.86 GB/s`), gated `ROUTE_SIMD_STRUCTURAL` on `<= 82`
    structural bytes per 1 KiB sample while reusing the sample as `SimdStructuralTapeParser`'s
    `initialTapeCap` (eliminating `flat-*` `-14%` to `-18%`, `h5m-jsonb` `-4%` to `-6%`,
    `wide-*` Len/TU `-21%` to `-25%`, and `NUMBERS_MIXED` `-7%` to `-11%` regressions while
    retaining `wide-1mb` `REJECT` `-40.7%`, `twitter.json` `-12%`/`-27%`/`-31%`, and
    `JSONB_SPACED` `-24%`/`-34%`/`-23%`), declined escaped/UTF-8 heads in lenient mode
    (`ESCAPED_UNICODE` `-24%`, `twitter-jsonb-text` `-8%`), and skipped redundant root-object
    `rememberExemptShape` at `depth == 1` in `TapeParser.parseObjectTrackDup`.

## [Unreleased] - 0.3.1

### Changes

- Documentation & AI agent support: added scenario-driven decision guide
  (`docs/choosing-an-api.md`), refreshed `docs/guide.md` for Java 22+ and
  byte/tape/streaming APIs, added root `llms.txt`, and published three
  `agentskills.io`-compliant Agent Skills under `skills/` (`jjq`,
  `jjq-mapper`, `jjq-quarkus`, installable via `npx skills add Hyperfoil/jjq`).
- `jjq-core` / `jjq-cli` / `jjq-vector`: pre-0.3.1 correctness fixes, API additions, and tape/byte serialization optimizations.
  - `jjq-core` correctness & API additions:
    - Stripped leading UTF-8 BOM in `JqValues.parseAll(byte[], int, int)`; added
      `parseStrict(byte[], int, int)`, `parseStrict(InputStream[, ParseOptions])`,
      `parseDocument(InputStream)`, and `parseDocumentStrict(String|InputStream[, ParseOptions])`.
    - Fixed `abs` and `length` across all VM and registry dispatch paths (`Long.MIN_VALUE`
      overflow, >64-bit `BigInteger`, non-number passthrough for `map(abs)`, and exact
      upstream `jq` negative-zero parity: `abs(-0.0) == -0.0`, `length(-0.0) == 0.0`).
    - Fixed `BytOutput.toByteArray()` aliasing on reusable buffers and fixed post-0.3.0
      performance regressions (#316, #317).
  - `jjq-core` eager & programmatic byte serialization:
    - Reduced `JqValues.findJsonKeySlot()` contention and repeated key lookups during
      `JqObject.appendToBytes()` via a 2-way set-associative `JSON_KEY_SLOTS` table
      (8192×2) with `equals` fallback, lazy comma-prefixed key bytes, and a per-`BytOutput`
      contiguous shared-keys prefix cache (-24.6% on 4-thread 127-key homogeneous arrays,
      -31.2% on 2,000 distinct interned keys, -45.9% on 2,000 non-interned keys; #327).
    - Added zero-copy oversized buffer handoff (preserving pooled `BytOutput` scratches via
      buffer swap/detach) and O(1) allocation-free structural size hints across
      `JqValues.serializeToByteOutput`, `serializeToBytes`, `serializeTo(OutputStream)`,
      and `serialize` (-16.2% to -20.3% latency and -65% to -72% allocation on 1.5–4 MB
      programmatic leaf arrays, -7.4% / -31.3% alloc on opaque lazy wrappers; #331).
    - Fused quote and raw byte writes in `JqString.appendToBytes` via
      `BytOutput.writeQuotedBytes`, short-circuited `JqString.EMPTY` via
      `writeTwoBytes('"', '"')` (avoiding lazy 16 KB `charScratch` allocation), and routed
      escaped deferred / `cleanMemo == 2` strings and non-interned keys through
      `BytOutput.writeJsonString` (-11.0% latency and -7.6% allocation on mixed deferred
      string arrays, -6.3% on eager 14 MB production upload serialization, -6.7% on uncached
      14 MB `appendUncachedToBytes`; #336).
    - Replaced manual multi-width `VarHandle` `BytOutput.copySlice` in `writeKey`,
      `writeQuotedKey`, and `JqObject`/`JqDocument` key/scalar writes with direct
      `System.arraycopy` via `BytOutput.writeBytes` (caching `pos` locally), eliminating
      redundant bounds traps in C2 loops (-6.1% on eager 14 MB serialization, -6.2% on
      uncached 14 MB serialization, -13.7% on small objects, zero regression on wide
      127-key shared schemas).
  - `jjq-core` `JqDocument` tape serialization, overlays, and interning:
    - Added zero-copy compact serialization fast path, sparse non-canonical scalar patching,
      and zero-extra-tape subtree span copy for `JqDocument` (`toJsonBytes`, `writeTo`,
      `toJsonString`) and tape-backed `JqObject`/`JqArray` via `JqValues` with `jjq-vector`
      parity — O(1) zero-copy views for pure compact roots (0.002 µs vs 9.3 ms on 14 MB),
      -90.4% (10.4x faster) on the real 14 MB production upload (30 sparse `>=1e7` decimals),
      -75% (4x) on embedded subtrees, and 0% parse-time regression (#328).
    - Decoupled `JqDocument.cleanKeysState` from `compactLayout`, added SWAR ASCII
      short-circuiting to `isCleanCopyableKey()`, and fused quoted clean-key/string copies
      in `appendTapeToBytes()` (-54.5% / 2.20x faster on PostgreSQL `jsonb`-spaced 14 MB
      documents, -53.8% with UTF-8 present, -16.2% on multi-line pretty JSON; #330).
    - Eliminated full-document `isAllPrintableAscii()` rescans on non-compact `jsonb`-spaced
      and pretty payloads via a `!compactLayout`-gated 3-constant shift-fused
      `TapeParser.scanCleanKey()` while upgrading compact `isAllPrintableAscii()` to 8 KB
      C2 SuperWord autovectorization (-17.0% L1D misses, -18.3% dTLB misses, -1.5% to -3.7%
      on 14 MB parse+serialize, -13.7% on pretty `twitter.json`, keeping `KEYS_CLEAN` even
      with non-ASCII UTF-8 string values; #332).
    - Stored `w1` (bytes `[8..15]`) inline on `JqValues.InternSlot` (single 64-byte cache
      line, zero `keyBytes` allocation for `<= 24 B` keys), upgraded per-thread `INTERN_L1`
      to 2-way set-associative 1024×2 (99.95% vs 61.8% hit rate on 981-key schemas), added
      SWAR `packShortBytes`, and hoisted `internL1()` across multi-key tape loops (-29.2% on
      short keys, -23.6% on `17..24 B` keys, -18.5% on 14 MB `toJqValue()`, -17.0% to -18.5%
      on lazy `JqObject` `forEach`/`keySet`/`keyAt`; #333).
    - Added tape-preserving copy-on-write overlays via `JqObject.withOverlay(...)` and routed
      `JqObject.with()`, `without()`, and `merge()` on tape-backed objects through flat
      depth-1 `TapeOverlay` (keeping `JqObject` at 32 bytes, resolving keys in one
      length-bitmask pass without interning/materializing untouched fields, and splicing or
      streaming untouched spans directly in `JqDocument.appendTapeOverlayToBytes`: -84.7% /
      6.53x faster and -94.0% allocation on 2-field additions to 14 MB `pcp_time_series`,
      -79.0% / 4.76x end-to-end with serialization, -80.6% on mixed override+remove+add,
      -56.2% on `jsonb`-spaced tapes, and -63.7% / -66.5% alloc on 14 MB root mutations; #334).
    - Split `JqDocument.appendTapeToBytes` into `appendTapeObjectToBytes` and
      `appendTapeArrayToBytes` inlining hot scalars (`TAG_STRING_CLEAN`, canonical
      `TAG_NUMBER`, `null`/`true`/`false`) with hoisted locals, single capacity checks,
      direct `System.arraycopy`, and `INT_BE` boolean/null stores (-30.0% / 1.43x faster on
      `jsonb`-spaced 14 MB, -64.5% / 2.82x and -63.8% alloc on spaced `numbers-1mb`, -15.9%
      on pretty `twitter.json`, -42.7% on small subtrees, -26.7% on `jsonb`-spaced overlays;
      #335).
  - `jjq-cli`: implemented `-c -S` sorted compact output, `-c -C` compact container
    colors, `--` end-of-options separator, argument bounds checks, `-f` positional
    file handling, `-e` exit-code truthiness on last output (`0`/`1`/`4`), `-R` CRLF
    and trailing-empty fixes, and direct `JqYaml.toYaml(value, out, options)` + byte-direct
    YAML input streaming.
  - `jjq-vector`: moved JMH dependencies and benchmarks to `test` scope so `jjq-vector`
    ships without compile-scope JMH references; added `--add-modules=jdk.incubator.vector`
    for Javadoc generation; capped SIMD block species to `SPECIES_512` to prevent
    `long` bitmask overflow on wider SVE/AVX registers.
- `jjq-jakarta` / `jjq-quarkus`: opt-in lazy `JqDocument` deserialization for Hibernate
  `JqValue` columns (#329).
  - Added `@JqValueColumn(lazy = true)` (backed by Hibernate `AttributeBinder`
    `JqValueColumnBinder`), `JqValueLazyJavaType` (for direct `@JavaType`),
    `JqValueJavaType(boolean lazy)` + `LAZY_PARSE_PROPERTY` (`jjq.hibernate.lazy-parse`),
    and matching lazy handling in `JqValueFormatMapper` — deserializing loaded `byte[]`
    and JSON payloads via `JqValues.parseDocument(...).toLazyJqValue()` so untouched
    subtrees avoid eager object-tree allocation and automatically hit `#328`'s zero-copy
    compact serialization path on re-persist.
  - Added build-time `quarkus.jjq.hibernate.lazy-parse` in `jjq-quarkus` (wired via
    isolated `JjqHibernateRecorder` during `STATIC_INIT` only when `HIBERNATE_ORM` is
    present) and registered `JqValueJdbcType`/`JqValueJavaType`/`JqValueLazyJavaType`/
    `JqValueColumnBinder` for native-image reflection.
- `jjq-xml`: native byte-based `XmlParser` replacing StAX (#321) plus pre-0.3.1
  emission and safety features.
  - `XmlParser` parses UTF-8/BOM/encoding-declared bytes directly into `JqValue` with
    zero `java.xml`/Xerces runtime overhead (**2.4–3.0x faster** than Jackson 3 XML,
    **3.1–3.9x faster** than JDK DOM, with 2.4–3.2x lower allocation).
  - Added `XmlEmitOptions` (`DEFAULT`, `PRETTY`, `withIndentWidth`, `withXmlDeclaration`),
    configurable `XmlOptions.maxDepth`, `JqXml.parse(Reader)` / `toXml(Writer)` overloads,
    `JqXmlException` `Throwable cause` preservation, BOM stripping in `parse(String)`,
    `COERCE_NUMBERS` double-overflow fallback to `BigDecimal`, scalar number/boolean
    emission in `@attr` and `#text`, root `JqArray` rejection, attribute `\t`/`\n`/`\r`
    and text `\r` escaping, and XML 1.0 illegal-character / unpaired-surrogate rejection.
- `jjq-yaml`: native byte-based YAML parser optimizations (#320) plus emitter and
  API improvements.
  - Fused line scanning, depth-indexed schema key sharing, deferred strings, and
    direct integer/decimal parsing achieve **7.2–9.7x** faster parsing than Jackson 3
    YAML and **10.4–15.6x** faster than SnakeYAML 2.6 with **10–30x** less allocation.
  - Fixed `YamlEmitter` sequence-of-mappings indentation for all `indentWidth` (1–10),
    removed trailing spaces and spurious blank lines, added `HybridPool<StringBuilder>`
    and direct `BytOutput` emission (`JqYaml.toYamlBytes`, `toYaml(BytOutput)`), multi-doc
    emission (`toYamlAll`, `toYamlAllBytes`, `toYamlAll(OutputStream|Writer)`), missing
    `byte[]` overloads on `JqYaml` (`parseAll`, `parseAllAsArray`, `fromYaml`), and
    `YamlMapper` byte-direct reading plus `readValue(byte[]|Reader)`, `writeValueAsBytes`,
    `writeValue(OutputStream|Writer)`, and `YamlEmitOptions` support.
  - Fixed `YamlParser` null-defaulted constructors and plain-scalar quoting of `: `,
    `:\t`, trailing `:`, and `...` document-end markers.
- `jjq-mapper` / `jjq-mapper-jackson` / `jjq-mapper-jsonb` / `jjq-mapper-processor`:
  - Added `JqInclude.Include.NON_ABSENT` (and Jackson `JsonInclude.Include.NON_ABSENT`)
    omitting `null`, empty `Optional*`, and `AtomicReference(null)` while keeping `""`/`[]`/`{}`.
  - Added full `TypeToken<T>` convenience overloads on `JqMapper` and
    `writeJson(Object, Type, Writer)`.
  - Fixed `JqMapper.fromJson`/`fromJsonStrict` with `Class<T>` for scalars, collections,
    maps, JDK types, `Object`, `JqValue`, and reference arrays; fixed `Builder.build()`
    so `addMixIn`/`registerConverter`/bridge type converters override pre-registered
    `GeneratedMapping` and `EnumBinding`; fixed container `DirectReader` converter bypass;
    fixed declared-type `toJson`/`toJsonBytes`/`writeJson` to honor `wrapRootValue` and
    `prettyPrint`; capped `secureMappers` cache at 128 entries.
  - `jjq-mapper-jackson`: added `@JsonGetter`/`@JsonSetter` (field-backed and standalone),
    `@JsonDeserialize(as, contentAs)`, `@JsonAnySetter`/`@JsonAnyGetter` on `Map` fields
    and non-public methods (respecting subclass `enabled = false` overrides),
    `@JsonAutoDetect(fieldVisibility = NONE)`, superclass/interface `@JsonTypeInfo`/
    `@JsonSubTypes` lookup, and `JsonView`/`JsonGetter`/`JsonSetter` in `annotationNames()`.
  - `jjq-mapper-jsonb`: enabled package-private `@JsonbCreator` factory methods via
    `getDeclaredMethods()`.
  - `jjq-mapper-processor`: honored `@JsonIgnoreProperties(ignoreUnknown = true)` in
    generated mappings and direct readers, supported `NON_ABSENT`, walked superclasses
    for getter suppression, and routed `@JsonValue`, `@JsonGetter`/`@JsonSetter`,
    `@JsonDeserialize(as/contentAs)`, field `@JsonAnySetter`/`@JsonAnyGetter`,
    non-default `@JsonAutoDetect(fieldVisibility)`, and `@JsonbTypeSerializer`/
    `@JsonbTypeDeserializer` cleanly to the reflection path.
- `jjq-yaml`: YAML 1.2 plain-scalar quote handling (issue #319). A `'` or
  `"` inside a plain scalar is now an ordinary character and no longer
  suppresses the `: ` mapping-separator or ` #` comment rules. Inputs such as
  `- sed -n 's/^Main-Class: x//p' f` now parse as mappings and malformed forms
  such as `k: it's a: b, isn't it` are rejected, matching PyYAML/SnakeYAML
  (including comment boundaries after mid-scalar quotes). **Compatibility
  note:** previously accepted unquoted shell-command scalars can change shape
  or become errors; quote the whole scalar or use a block scalar (`- |`) for
  literal text.
- `jjq-mapper` / `jjq-mapper-processor`: `@JqName` on a non-public field
  with no public accessors now explicitly opts the field into mapping
  (issue #318), matching `@JsonProperty` behavior on both the generated and
  reflection paths. An empty `@JqName("")` still opts the field in under its
  default wire name without renaming; unannotated private accessorless
  fields remain excluded.
- `jjq-jsonb` / `jjq-quarkus`: Jakarta JSON-B 3.0 provider and Quarkus
  drop-in integration (issue #317). New `jjq-jsonb` module implements
  `JsonbProvider`, `JsonbBuilder`, and `Jsonb` backed by `JqMapper` +
  `JsonbAnnotationBridge`: JSON-B 3.0 config defaults/options, naming and
  ordering strategies, JSON-B visibility/accessor rules, date/calendar/time
  zone and number formatting, binary strategies, strict I-JSON, adapters,
  serializers/deserializers via JSON-P API-only tree adapters, JSON-P value
  binding, optionals, generics, polymorphic type-info chains, and validation
  rules (transient conflicts, duplicate names, creator constraints). The
  official `jakarta.json.bind:jakarta.json.bind-tck:3.0.4` runs with **zero
  exclusions across all 42/42 TCK classes (295 tests: 294 via Surefire including
  Weld SE CDI tests + `JSONBSigTest` via Failsafe, 0 failures, 0 errors, 6 upstream
  `@Disabled` skips)**.
  `jjq-quarkus` now ships the provider, registers a non-default CDI `Jsonb`
  producer honoring `JsonbConfigCustomizer` beans, wires ArC injection for
  adapter/serializer/deserializer components (CDI creator SPI), registers
  provider/component services for native image, and accelerates both
  `quarkus-rest-jsonb` (direct Vert.x buffer `JjqJsonbServerMessageBodyWriter`/
  `Reader`) and `quarkus-rest-client-jsonb` (`JjqJsonbClientMessageBodyWriter`/
  `Reader`) with build-time Gizmo 2 serialization mappings and direct readers
  (`JjqJsonbGeneratedRegistry`). Added `JsonbProviderBenchmark` (jjq-jsonb vs
  Yasson 3 vs Jackson 3) and optimized `jjq-jsonb` to performance parity with
  `jjq-mapper`.
  Pre-0.3.1 JSON-B & Quarkus additions and fixes: fixed custom `JsonbDeserializer`
  compatibility (issue #322): `TreeJsonParser` now advances to the opening/value
  event before invoking `deserialize` (matching Yasson/JSON-B spec so
  `parser.getObject()`/`getValue()`/`getString()`/`currentEvent()` work directly),
  lazily resolves `JsonProvider`, implements JSON-P 2.1 `getObjectStream`/
  `getArrayStream`/`getValueStream`/`skipObject`/`skipArray`, accepts arbitrary
  `JsonParser`/`JsonGenerator` implementations in `DeserializationContext`/
  `SerializationContext`, and stops inheriting class-level `@JsonbTypeDeserializer`
  onto concrete subtypes (preventing infinite recursion on polymorphic delegation);
  added build-time (`INFO`) and startup (`INFO`/`WARN`) diagnostics when JSON-B
  generated fast paths activate or are bypassed by `JsonbConfigCustomizer`/adapters/
  serializers, and allowlisted `io.quarkiverse.httpproblem.HttpProblem` serializers/
  deserializers so `quarkus-http-problem` no longer silently disables JSON-B fast
  paths (issue #324); anchored `JjqProcessor.reportJsonEndpoints` with
  `@Produce(MainClassBuildItem.class)` so the `#198` build-time JSON endpoint
  coverage report emits in test, package, and native builds instead of being
  pruned outside dev mode, and tailored `quarkus-rest-jsonb` drop-in builds to
  summarize JSON-B delegations at `INFO` (`DEBUG` per endpoint) rather than
  emitting false-alarm `WARN`s while remaining silent when `Capability.REST` is
  absent (issue #325); lowered the `quarkus.jjq.rest-replacement defaults to
  false` augmentation notice from `INFO` to `DEBUG` so multi-profile test runs
  avoid repeating it per build (issue #326);
  field-level and directional getter/setter `@JsonbDateFormat` (including
  `##time-in-millis` and custom locales) now work under default `JsonbConfig`; `JjqJsonb.toJson(..., Writer)`
  streams directly via `JqMapper.writeJson`; `toJson(Object, Type, OutputStream|Writer)`
  validates non-null `runtimeType`; `fromJsonBytes`/`writeToBuffer` accept explicit
  transport charsets and compact NDJSON framing without double decoding;
  `quarkus-rest-client-jsonb` auto-disables `quarkus.jjq.rest-replacement` when unset
  so JSON-B client providers own non-`@JqMapped` client DTOs; exposed 7 missing
  `quarkus.jjq.*` properties (`accept-case-insensitive-properties`,
  `read-unknown-enum-values-as-null`, `accept-single-value-as-array`,
  `order-map-entries-by-keys`, `sort-properties-alphabetically`, `wrap-root-value`,
  `unwrap-root-value`); added `JqValue` subtype validation (HTTP 400 /
  `ProcessingException`) and request-header charset handling to `JqValue` readers;
  fixed `JjqProcessor.devUiCard` for non-REST apps (`Optional<JjqEndpointReportBuildItem>`);
  added native-image reflection for package-level `@JsonbTypeSerializer`/
  `@JsonbTypeDeserializer`; and updated OpenAPI schema generation to unwrap
  `Optional<T>`/`AtomicReference<T>` and map `byte[]`/`char[]` to `"string"`.
  Follow-up review fixes: directional `JsonbSerializer`/`JsonbDeserializer`
  handling (one-sided converters use default binding for the missing
  direction, and config/annotation serializer/deserializer pairs merge per
  direction via `ValueConverter.supportsSerialization/Deserialization` and
  structural fallback mappings); full `BigDecimal`/`Number`/`Object`
  precision and scale preservation (`JqNumber` parsed-decimal scale metadata,
  including `1.20` and `1e400`); `JjqJsonb.toJson(object, runtimeType)`
  declared-type serialization and parameterized adapter matching (an
  adapter for `List<String>` no longer matches `List<Integer>`); JSON-P
  `TreeJsonParser` `getObject`/`getArray`/`getValue` advancement, `null`
  binding for non-`JsonValue` JSON-P targets, signed `BinaryDataStrategy.BYTE`
  bytes, container cycle detection (`List`/`Map`/`Object[]`), and directional
  `@JsonbNumberFormat` fallback; date/time fixes for config
  `##time-in-millis` and pattern formats on `java.time.*`, `Calendar` pattern
  timezone preservation, cached formatters, strict temporal offset parsing,
  and RFC 3339 signed/nano durations; serialization/deserialization
  performance work (direct `JqMapper` JSON/bytes streaming in `JjqJsonb`,
  cached encoding charset, direct UTF-8 stream paths, per-field direct
  read/serialize eligibility, precomputed constructor visibility, document
  order fast path, reusable cycle-detection map). Quarkus JSON-B CDI now
  relies on Quarkus's ordered `@All List<JsonbConfigCustomizer>` config
  producer, marks the jjq `Jsonb` producer `@Reserve @Priority(1)` so user
  `Jsonb`/`JsonbConfig` producers win, auto-scopes adapters as well as
  serializers/deserializers, and only auto-registers concrete injected
  dependencies with a valid constructor (skipping produced types and
  interfaces). Added review regression suites `JjqJsonbReviewTest`,
  `ParsedDecimalScaleTest`, `JjqJsonbCdiEdgeTest`, and
  `JjqJsonbUserOverrideTest`. Second review fixes: the parser's negative-
  scale `double` fast path now requires the scaled integer to fit the
  15-digit exact range (`totalDigits - scale <= 15`), eliminating
  `ArithmeticException: Rounding necessary` and IEEE-754 rounding on large
  positive-exponent literals (with a non-throwing `setScale` guard in
  `JqNumber.decimalValue`); `JavaTimeValueConverter` preserves
  `ZonedDateTime`/`OffsetDateTime` zones/offsets under config date patterns
  (using UTC only for zone-less temporals/`Instant`); Quarkus injected-bean
  auto-registration ignores private constructors; and `ClassMapping`'s
  direct-read eligibility honors bridge `requirePublicConstruction`.
- `jjq-core`: cold-path parse error diagnostics (issue #316). Added a
  throw-only `JsonDiagnostics` helper that rescans the input prefix for 1-based
  line and UTF-8 code-point column plus a capped expected/offending token
  snippet (`... at line L, column C: expected X but found Y`), with zero state
  added to fast parse/validation loops. Wired into byte-based strict/lenient
  tree and tape parsers and `JsonStreamReader` framing/stream errors;
  trailing tokens now report their real position/token instead of the legacy
  flat EOF message, and invalid escapes, numbers, UTF-8, NUL/BOM policies,
  duplicates, truncated containers/strings, multiline/UTF-8 inputs, and
  vector-kernel scalar fallbacks carry consistent coordinates. Added
  `JsonDiagnosticsTest`, `VectorParseDiagnosticsTest`, and a CLI stderr
  diagnostic test. Follow-up review fixes: `applyStreamToBytes` /
  `applyStreamStrictToBytes` now match `applyStream` diagnostics on framing
  and record-body errors (buffer-origin tracking across resets/compactions,
  seeded fallback tail reader), `JsonStreamReader` tracks split `\r\n` across
  refills and shares UTF-8 stepping with `JsonDiagnostics`, record parse
  errors are rebased to stream-absolute line/column, and strict
  `LoneSurrogatePolicy.REPLACE` rejects unpaired surrogate escapes in keys in
  the tree parser like the tape parser. `jjq-cli` parallel NDJSON fallback
  rebases diagnostics from the resumed chunk to file-absolute coordinates.
  Second review pass: `JsonDiagnostics.advance` now uses 32-byte/8-byte SWAR
  LF-counting (scalar fallback only on blocks with CR) plus 8-byte ASCII
  code-point tail counting to cut streaming position-tracking overhead, and
  `JqProgram` stream parse rebase catches are narrowed to parsing/byte-plan
  extraction so consumer and VM `IllegalArgumentException`s propagate
  untouched.
- `jjq-core`: general jq queries on `JqProgram.apply(JqDocument)` /
  `applyAll(JqDocument)` no longer fall back to full `doc.toJqValue()`
  materialization (issue #315). `JqDocument` adds `toLazyJqValue()`, returning
  ordinary `JqObject`/`JqArray` instances with embedded tape-backed lazy
  object/array views, so `JqValue`'s sealed hierarchy and array-backed hot
  paths stay unchanged. Queries such as `group_by`, `map`, arithmetic, string
  interpolation, `sort_by`, and compound `select` materialize only touched
  fields/subtrees while preserving eager serialization, equality, hashing,
  mutation helpers, and error parity. Added
  `JqDocumentGeneralQueryBenchmark` (twitter.json, numbers-1mb.json,
  production-upload-14mb.json), lazy-value differential tests, and `JqDocument`
  variants of the conformance/upstream suites. On the 5-query benchmark mix:
  twitter 0.12 ms vs 1.11 ms old fallback (9.5x), numbers-1mb 7.68 vs 13.30 ms
  (1.73x), production-14mb 0.190 vs 31.52 ms (166x); representative pre-parsed
  `JqValue` VM benchmarks show no regression beyond noise. Follow-up review
  fixes: lazy tape key offsets/hash index (adaptive for wide objects) remove
  quadratic `equals`/`compareTo`/`keyAt`/`valueAt` cliffs, unclean keys
  canonicalize for byte serialization, unpaired surrogates emit valid `?` in
  byte escape paths (including the vector kernel), plain-integer lazy numbers
  skip per-value `JsonByteReader`, `TapeList.get(0)` avoids offset-array scans,
  and lazy caches are volatile for shared views.
- `jjq-core` / `jjq-mapper` / `jjq-mapper-processor`: pure-core clean-ASCII
  scanning for long strings now uses an FFM `MemorySegment`-backed 4-char
  SWAR scan at >=128 chars, keeping the existing table scan for short strings
  and tails (issue #312). Generated `_JqMapping.appendJsonBytes` /
  `appendJsonBytesBody` key writes use packed big-endian `int`/`long`
  constants (`BytOutput.writeKey4` / `writeKey8`) instead of aliasing
  `System.arraycopy`, with a `byte[]` fallback for keys outside 4..16 bytes.
- `jjq-cli`: direct byte-buffered output writer (`CliFormatter`/`CliOutput`,
  1 MiB flush cadence, per-record live flush for stdin/interactive/`--unbuffered`)
  avoiding per-value `String` conversion for compact/raw/pretty JSON, with
  byte-based pretty printing (`-S`, `--indent`/`--tab`, `-C`). Added opt-in
  parallel NDJSON processing (`-P`/`--parallel`, `--threads N`, 256 KiB-1 MiB
  newline chunks, ordered bounded-window output, safe sequential fallback on
  multi-line cuts/parse/runtime errors), `--unbuffered`, and `xml` support in
  `--input-format`/`--output-format` via `jjq-xml` (issue #314). Also added
  `JqString.appendRawToBytes` for direct raw string output. Follow-up review
  fixes: `-S` preserves duplicate keys without `O(N^2)` lookups, whitespace +
  mid-stream BOM chunk boundaries stay sequential-equivalent, `writeUTF8`
  emits valid `?` for unpaired surrogates, `debug`/`stderr` filters stay
  sequential, large `--argjson` hash-index publication is volatile, and
  single-chunk files stream sequentially without copying.
- `jjq-core`: added a composable on-demand query plan (`OnDemandPlan`) and
  direct bytes-to-bytes output APIs (issue #313). Multi-output filters such
  as `.statuses[] | {id, name: .user.name}` and compound `select(...)`
  predicates over `has`/`not`/`and`/`or`, nested projections, comma,
  optional `?`, array construction, literals, and `length` execute directly
  on raw UTF-8 bytes. `JqProgram.applyAll(byte[])`, `applyToBytes`,
  `applyStrictToBytes`, `applyStreamToBytes`/`applyStreamStrictToBytes`, and
  `applyArrayStreamToBytes` emit compact raw slices for clean strings and
  canonical integers without `JqValue` allocation, restore the output mark
  on any fallback, and validate skipped syntax so malformed input matches VM
  errors byte-for-byte; strict emission is paired with
  `StrictByteValidator`/`jjq-vector` validation. Streaming keeps split
  number/literal records intact, handles fallback records without buffering
  the remaining stream, preserves leading-only BOM semantics, and canonicalizes
  raw control/invalid-UTF-8 slices before output. Added differential tests
  (`OnDemandPlanTest`) and JMH rows (`JqOnDemandBenchmark`).

## [0.3.0] - 2026-12-15

### Breaking Changes

- `jjq-jackson`: migrated to Jackson 3 (`tools.jackson.databind.*`). Projects
  still on Jackson 2 (`com.fasterxml.jackson.databind.*`) should stay on
  `0.2.4` for `jjq-jackson` (note: `jjq-mapper-jackson` continues to support
  both Jackson 2.x and 3.x annotations).
- `jjq-quarkus`: migrated to Quarkus 4 (`4.0.1`) and dropped RESTEasy Classic
  (`quarkus-resteasy`) support in favor of Quarkus REST (`quarkus-rest`, issue
  #222). `quarkus.jjq.direct-readers` (#206) and `quarkus.jjq.rest-replacement`
  (#282, when jjq is the sole JSON REST engine) now default to `true`.
- Security hardening defaults: strict JSON parsing now caps number token length
  and scale (`1000` / `10000`, issue #307), `YamlOptions` caps nesting depth
  and alias expansion (`200` / `50`, issue #308), `XmlEmitter` rejects invalid
  XML 1.0 element/attribute names (issue #309), and `jjq-mapper` enforces
  `BitSet` size caps, IP-literal `InetAddress` parsing without DNS lookups,
  strict binding depth, and a charset allowlist (issue #303).

### Changes

- `jjq-xml`: pooled hardened StAX `XMLInputFactory` via `HybridPool`, reused
  depth-indexed element frames with lazy attribute/child maps, direct
  `getTextCharacters()` whitespace detection, and shared/interned element keys
  in `XmlParser`; added ASCII name-validation table, bulk escape slices,
  direct number emission, and 2-pass object traversal in `XmlEmitter`.
- `jjq-yaml`: added a byte-range fast path for unambiguous plain scalars
  (canonical longs, lowercase booleans/null, non-ASCII and >5-byte
  `t`/`f`/`y`/`n`/`o` strings, and comment-terminated continuation skip) in
  `YamlParser`; switched `YamlEmitter` to zero-allocation `keyAt`/`valueAt`
  object iteration, bulk indentation/quoting slices, hex lookup escapes, and
  direct `JqNumber.appendTo`.
- `jjq-yaml` / `jjq-core`: `YamlParser` now parses plain inline map entries
  (`- key: value` first lines and continuation entries) through byte-range
  fast paths, avoiding line/MapEntry allocations and reusing the byte-range
  key hash across intern probing and second-sighting admission. `JqObject.Builder`
  replaced its large-builder `HashMap` duplicate index with a flat packed
  open-addressing long table, eliminating lenient-map node/resize overhead
  while preserving insertion order and last-wins replacement (issue #311).
- `jjq-core` / `jjq-vector`: eliminated `VarHandle` range checks in `Utf8`
  bulk validation loops and added exponent fast-skip to
  `VectorStrictValidateKernel.validateNumber`.
- `jjq-mapper`: `JqMapper.fromJsonStrict(byte[], int, int, Class/Type)` now
  copies the borrowed slice before parsing when `unwrapRootValue` is enabled,
  so bound DTOs with `JqValue` fields cannot retain deferred strings into a
  recycled pooled buffer (issue #310). `JqValues` byte-array parse and
  document Javadocs now document the non-mutation/retention contract.
- `jjq-xml`: `XmlEmitter` now validates every emitted element and attribute
  name against the XML 1.0 `Name` production, throwing `JqXmlException` for
  forged/malformed names (punctuation, whitespace, controls, invalid starts)
  while preserving namespace prefixes and Unicode names (issue #309).
- `jjq-yaml`: recursion-depth and alias-expansion hardening (issue #308).
  `YamlOptions` gained `maxDepth` (default 200, safely below JVM stack
  overflow even with `-Xss512k`) and `maxAliasExpansion` (default 50 expanded
  collection nodes), with value-based `with*` factories and backwards-
  compatible constructors. Block mappings/sequences and flow maps/sequences
  throw `JqYamlException` on excessive nesting, and exponential alias-chain
  ("billion laughs") documents are rejected at parse time before emit/traversal
  can expand them.
- `jjq-core` / `jjq-schema` / `jjq-mapper`: bounded JSON number token length
  and exponent/scale (issue #307). `ParseOptions` gained
  `maxNumberLength` / `maxNumberScale` (defaults 1000 / 10000, value-based
  equality) enforced by strict parsing, cursors, streams, validators, and
  vector kernels; schema `multipleOf`, jq `+`/`-`, `BigInteger` binding, and
  integral/temporal conversions fail fast on huge-scale values.
- `jjq-mapper-jsonb` / `jjq-mapper-processor` / `jjq-quarkus`: expanded
  Jakarta JSON-B 3.0 annotation coverage (issue #306). The bridge now
  honors `@JsonbProperty(nillable)`, bare-property opt-in, directional
  `@JsonbTransient` getter/setter splits, inherited and package-level
  `@JsonbNillable`, `@JsonbTypeInfo`/`@JsonbSubtype` polymorphism,
  `@JsonbPropertyOrder` (Java names translated to wire names),
  `@JsonbDateFormat` (field/accessor/type/package, `##default` and
  `##time-in-millis` handling), `@JsonbTypeAdapter`,
  `@JsonbVisibility`, and `@JsonbNumberFormat`. The annotation processor
  generates equivalent mappings/converters for `@JqMapped` types, and
  `jjq-quarkus` discovers JSON-B polymorphic families at build time,
  registers adapter/visibility classes for reflection, and maps JSON-B
  polymorphism into OpenAPI schemas.
- `jjq-core`: shared 256-byte hex-nibble table for all `\uXXXX`
  decoding (lenient string unescape, strict validation, tape parser,
  and direct-reader escape checks, issue #304).
- `jjq-mapper` / `jjq-mapper-jackson` / `jjq-quarkus`: `@JsonView` and
  native `@JqView` support (issue #297). Properties participate when the
  active view is the same class or a subtype of a declared view;
  unannotated properties follow `defaultViewInclusion` (Jackson
  `DEFAULT_VIEW_INCLUSION`, default true). `JqMapper` gained
  `withView(Class)`, `toJsonWithView`, `toJsonBytesWithView`,
  `toJqValueWithView`, `fromJsonWithView`, and
  `Builder.defaultViewInclusion(boolean)`. Quarkus REST resolves endpoint
  and body-parameter view annotations once per method (cached), and
  `quarkus.jjq.default-view-inclusion` exposes the config knob. Generated
  `@JqMapped` mappings emit view guards and are used under a view; older
  generated classes, POJO builders, and identity mappings fall back to
  reflection. Direct readers stay bypassed under a view.
- `jjq-quarkus` / `jjq-jakarta`: HTTP parity with `quarkus-rest-jackson`
  (issue #296). Endpoints without `@Produces` default to
  `application/json`; providers also claim `text/json` (Quarkus REST
  ungroups `+json` suffixes). Request bodies with a non-UTF-8 `charset=`
  are transcoded to UTF-8 before strict parsing, responses are encoded in
  the negotiated charset, and `text/json` request/response bodies are
  matched. Server `Multi<T>` endpoints stream one JSON object per line for
  `application/x-ndjson` / `application/stream+json` (and JSON event data
  for `text/event-stream`); client `Multi<T>` methods read line-delimited
  responses. Line-delimited items are always compact, even when
  `pretty-print` is enabled. Empty or JSON-`null` bodies bind
  `Optional.empty()` instead of null, while primitive targets are rejected
  with `400` instead of an unboxing `NullPointerException`. `JqValue` parameter conversion is
  registered for client-only applications, and `@RegisterRestClient`
  response payloads are scanned for direct-reader generation when
  `rest-replacement=false`.
- `jjq-quarkus` / `jjq-jakarta`: per-endpoint and per-client mapper
  customization and role filtering (issue #296). `@CustomSerialization` /
  `@CustomDeserialization` accept a `BiFunction<JqMapper, Type, JqMapper>`
  on a resource method or class, with `JqMapper.toBuilder()` seeding a
  variant from the application mapper. `ContextResolver<JqMapper>` is
  honored by the portable and Quarkus server/client providers, and
  `@ClientObjectMapper` on a REST client static method selects a mapper
  per interface. Both hooks are resolved through build-time generated
  registries that call the mapper methods/construct the functions directly,
  with no runtime reflection. `@SecureField` hides role-guarded properties
  using the JAX-RS `SecurityContext`, with `@EnableSecureSerialization` /
  `@DisableSecureSerialization` method and class overrides; generated
  `@JqMapped` mappings emit role guards while unguarded types keep their
  direct-to-bytes path. Raw `JqValue` server/client providers also consult
  the endpoint's `ContextResolver<JqMapper>` and custom annotations for
  pretty-printing and strict parse options.
- `jjq-quarkus` / `jjq-jakarta`: Hibernate JSON/XML `FormatMapper` parity
  (issue #298). `JjqFormatMapper` now honors
  `quarkus.jjq.rest-replacement`, so JSON columns accept plain or
  Jackson/JSON-B-annotated POJOs, scalar/nested collections, arrays,
  arbitrary maps, generic wrappers, UUIDs, temporal values, and polymorphic
  families in addition to `JqValue`, raw `String`, and `@JqMapped` types.
  Direct `JqValueFormatMapper` construction keeps the strict
  `@JqMapped`-only scope by default. When `jjq-xml` is an application
  dependency, a `@PersistenceUnitExtension` `@XmlFormat` mapper backed by
  `jjq-xml` supports XML columns, including collection/array wrappers, and
  SQLXML/SQLXML-array columns are included in native-image reflection
  registration. Hibernate 7/8's Oracle OSON streaming hooks remain on the
  standard `CharSequence` path because they require Jackson
  parser/generator types.
- `jjq-quarkus`: Jackson-free ecosystem integrations (issue #300): a
  JVM-mode Vert.x `JsonCodec`/`JsonFactory` for `JsonObject.mapFrom`/`mapTo`
  and `Json.encode`/`decodeValue`, a Qute `ValueResolver` for navigating
  `JqValue` trees, and a Dev UI card with mapping, endpoint, direct-reader,
  and annotation-bridge details. Quarkus 4.0.1 native images still force the
  Jackson Vert.x factory via a GraalVM substitution; WebSockets Next, Redis,
  and Kafka/Messaging remain blocked by their hard `quarkus-jackson`
  dependency.
- `jjq-quarkus`: JSON capability declaration and SmallRye OpenAPI schema
  integration (issue #299). The extension now provides
  `io.quarkus.json`, `io.quarkus.rest.json`, and
  `io.quarkus.resteasy.reactive.json`; when `quarkus-smallrye-openapi` is
  present, a conditional OpenAPI filter applies native `@JqName`,
  `@JqIgnore`, `@JqRequired`, `@JqNaming`, `@JqType`, and `@JqKeys` to
  generated schemas (renames, exclusions, required properties, naming
  strategies, and `oneOf`/discriminator mappings).
- `jjq-quarkus`: mapper customization and configuration parity (issue #295).
  Applications can now customize the CDI mapper with `JqMapperCustomizer`
  beans (priority-ordered, run once before `build()`), or replace it
  entirely with their own `@Produces @Singleton JqMapper` producer; the
  extension producer is a CDI `@Reserve` bean and backs off instead of
  failing with an ambiguous resolution. Custom `AnnotationBridge`
  implementations are discovered from CDI beans and `META-INF/services`;
  because static codegen cannot see them, a non-built-in bridge disables
  generated mappings, compiled enum bindings, baked polymorphic tables and
  direct readers, leaving the reflective path in charge. `quarkus.jjq.*`
  gained `serialization-inclusion`, `property-naming-strategy`, `timezone`,
  `write-dates-as-timestamps`, `pretty-print`,
  `accept-case-insensitive-enums`, `fail-on-null-for-primitives`,
  `fail-on-empty-beans`, and `duplicate-key-policy` (raw `JqValue` REST
  readers now honor the mapper's strict parse options instead of always
  using the defaults, and the raw `JqValue` writers honor `pretty-print`).
- `jjq-quarkus`: fix REST model discovery, native-image reflection, and the
  polymorphic codegen cap (issue #287). JAX-RS resource interfaces with a
  concrete implementation are now classified as server resources, so their
  request bodies stay read targets instead of generating response readers.
  REST client interfaces are likewise excluded from the server endpoint
  report. Client media
  directions follow the MicroProfile REST Client spec (`@Consumes` is the
  outbound body, `@Produces` the inbound response). Native-image reflection
  now covers `@JqMapped` fields, `@JqBuilder`/`@JqConverter` classes,
  `@JqAdapter` target types, and Jackson
  builder classes, multipart `@RestForm`/`@BeanParam` parts, polymorphic
  family bases and subtypes, Hibernate
  `@JdbcTypeCode(SqlTypes.JSON / JSON_ARRAY)` fields, reflective enum
  fallbacks, and external unindexed JAR hierarchies via a deployment
  classloader fallback. Enum discovery no longer stops when no bridge
  module is present, so native `@JqEnum`/`@JqName` enums also get compiled
  bindings (or reflection registration when the binding cannot be
  expressed). Polymorphic families and key-presence rules with
  more than ten entries no longer fail augmentation: `Map.ofEntries` and
  varargs `List.of` replace the fixed-arity overloads. DTOs behind
  dynamically built `Response` entities and `ExceptionMapper` bodies remain
  explicitly registration-only (documented in `jjq-quarkus/README.md`).
- `jjq-quarkus`: `quarkus.jjq.rest-replacement` now defaults on when jjq
  is the sole JSON REST engine, making plain, Jackson-annotated, and
  JSON-B-annotated models work across server and client without
  `@JqMapped` (issue #282). When `quarkus-rest-jsonb` /
  `quarkus-resteasy-jsonb` is present the default flips to off so JSON-B
  keeps serving its models; an explicit `true`/`false` always wins. The
  resolved mode is computed once at augmentation and recorded as a
  singleton bean; provider constructors now take that bean instead of the
  build-time config.
- `jjq-mapper`: broad Jackson/JDK binding parity and tree-free fast paths
  (issues #206, #227, #228, #230, #283–#294, #303): direct byte-to-object
  readers expanded to POJOs, nested types, collections, arrays, `Optional`,
  and enums (enabled by default); tree-free reflection serialization and
  deserialization; generic bean binding, map keys/`EnumMap`/queues, mix-ins
  and `JqModule` SPI, converter registration, standard JDK types and Base64
  `byte[]`, `@JsonValue`/visibility/superclass inheritance, `@JqUnwrapped`/
  `@JqRootName`/`@JqRawValue`/back-references, enum defaults, mapper-wide
  binding defaults, `updateValue`/`convertValue`, and deserialization
  hardening.
- `jjq-quarkus`: Quarkus 4 migration, direct pooled Netty `ByteBuf` responses
  and zero-copy heap `ByteBuf` request slicing, REST Client providers, and
  build-time REST model discovery with contention-free verdict caches (issues
  #222, #266, #270–#281).
- `jjq-core` / `jjq-vector`: path-guided on-demand extraction
  `JqProgram.apply(byte[])` / `applyStrict(byte[])` (issue #211), tape-backed
  `JqDocument` multi-query parser with optional JDK 27 SIMD kernels (issue
  #218), SWAR key interning / UTF-8 validation, and `JqObject` footprint
  reduction.

## [0.2.4] - 2026-10-27

- Opt-in direct byte-to-record readers for REST requests (issues
  #170-#175): Quarkus augmentation compiles one reusable reader per
  eligible flat `@JqMapped` request record (`String`/`int`/`long`/
  `boolean` plus boxed, basic wire naming and required presence) from
  its immutable binding schema, and `JqMapper.fromJsonStrict` consults
  it before the tree path. Anything outside the canonical fast path —
  unknown or escaped names, nested values, accepted coercions,
  duplicates, malformed input — falls back to the identical strict
  parse-plus-map path, so behavior never changes; user constructors run
  only after full validation. Disabled by default
  (`quarkus.jjq.direct-readers`, zero footprint change when off).
  Measured on Temurin (bytes-to-DTO at matched strictness, 3 forks,
  `-prof gc`, non-overlapping 99.9% CIs): flat5 ordered 141ns to
  95ns (-33%) at 424B to 152B (-64%); flat20 ordered 790ns to
  681ns (-14%) at 1384B to 480B (-65%), order-insensitive while
  the baseline pays a reorder tax (1154ns). Dispatch overhead is
  ~3ns. Fallback shapes (unknown keys, coercions) cost more than
  the baseline path and are reported separately, never as
  representative traffic. Gates: full reactor green; packaged-JVM
  and native-image integration suites 42/42 on REST and Classic
  stacks (native images 53/55MB, 15ms startup); JVM startup
  unchanged (0.43s with or without readers); async-profiler shows
  the reader at 0.3% CPU and 0.5% allocation at 43k rps with
  request-body buffering dominating instead; generated readers
  stay under 6KB (flat) and 16KB (20 fields).
- Tree-free response serialization for mapped types (issue #175):
  generated mappings write nested `@JqMapped` records and POJOs
  straight to bytes via the mapper instead of per-field `JqValue`
  trees, and the Jakarta writer emits collections and maps of
  mapped elements entry by entry. Output bytes are unchanged;
  arrays, polymorphic families, and unmapped shapes keep the tree
  path. Measured on Temurin (DTO-to-bytes at matched output, 3
  forks, `-prof gc`, non-overlapping 99.9% CIs): nested-POJO
  record -35% latency / -63% allocation (String) and -22% / -68%
  (bytes); nested-record control unchanged; the demo nested-GET
  deficit vs Jackson (-6%, two rounds) closes to parity.
- Structural JSON diff in `jjq-core` (issue #168): strict RFC 6902
  `diff`/`apply` over `JqValue` (apply round-trips every diff;
  upstream json-patch-tests green) plus lenient comparison reports
  with ignore-paths and jq-style rendering. Core jar grows ~7%.
- New opt-in `jjq-schema` module: zero-dependency JSON Schema
  validation over `JqValue` (issue #167, pragmatic 2020-12 subset
  with draft-07 compatibility). Schemas compile once into an
  immutable graph shared across documents and threads; boolean and
  reporting execution share assertion semantics, with bounded
  diagnostics only on failure. Local `$ref`/`$defs` with cycle
  rejection; exact numeric equality; official test suite run
  report-only (1648 passed, 0 mismatched).
- Lenient JSON parsing rejects single-quoted strings (#166):
  a bare `'` in value position throws instead of silently
  misparsing into garbage numbers (zero-digit numbers fell
  through with nothing consumed while the array loop skipped
  a byte per element). Other lenient tolerance is unchanged.
- Pluggable YAML tag constructors (issue #165, SnakeYAML
  `Constructor` parity for explicit tags): new `YamlConstructor`
  handler plus immutable `YamlTagConstructors` registry, with
  `parse`/`parseAll` overloads. Nodes decode normally first, then
  the registered handler replaces the value (anchors see the
  result). Untagged scalars never consult handlers and mapping
  keys stay strings, so default parsing is unchanged.
- YAML emitter options (issue #164): new `YamlEmitOptions` (indent
  width 1-10, block/flow style per sequences and mappings) with
  `toYaml` overloads for values, streams, and writers. Defaults
  reproduce the historical output byte-for-byte; flow scalars quote
  `,[]{}` and flow-significant colons, and flow collections force
  flow for everything nested inline with them.
- YAML emitter quotes scalars holding control characters (#163):
  C0 (except tab), DEL, and C1 force double-quoted output (`\xXX`,
  `\uXXXX`) instead of raw bytes that strict parsers reject.
- Absent/explicit-null collections bind null (issue #155, Jackson/JSON-B
  parity): `List`/`Set`/`Map` fields, absent keys, and top-level generic
  collections bind `null` instead of empty on the reflective and generated
  paths (arrays already bound null). POJO absent keys still keep field
  initializers; explicit nulls overwrite. Null elements inside present
  collections bind per-element as before.
- Document the SmallRye OpenAPI limitation (issue #154, docs minimum):
  jjq-native annotations (`@JqName`, `@JqIgnore`/skipped accessors, naming,
  inclusion, access-direction, `@JqField`, `@JqType`/`@JqKeys`) affect
  runtime binding only and are invisible to the schema scanner. Polymorphic
  families still need hand-maintained `@Schema(oneOf/discriminatorMapping)`,
  guarded by a spec-vs-mapper test. A synthesizing SmallRye customizer is
  the deferred full fix.
- Request parse/bind failures support RFC 9457 problem details (issue #153).
  An explicit `application/problem+json` Accept enables the JSON error shape;
  `q=0` and a higher explicit `text/plain` preference keep plain text.
  The default remains plain text. With `quarkus-http-problem` installed,
  Quarkus automatically produces a policy making jjq errors problem details
  without client opt-in. jjq writes the response itself without another JSON
  engine; http-problem's own JSON-provider requirement is unchanged.
  Details retain the existing diagnostic size bound, `instance` contains
  only the request URI path, and other exception mappings stay untouched.
- Mapper polymorphism covers key-presence and discriminator-as-field
  families (issue #151): `@JqType` gains `existingProperty` (the
  discriminator is a real mapped field — reads dispatch on it, writes emit
  it, no injection or strict-mode stripping) with explicit `mappings`
  (`@JqSubtype` entries, many-to-one allowed), and `@JqKeys`/`@JqKey`
  dispatch ordered key-presence rules with an optional default subtype.
  Missing, null, non-string, unknown, and unmapped discriminator values
  fail fast naming the family, property, and offending value. The Jackson
  bridge maps `As.EXISTING_PROPERTY` to the same behavior. Sealed permits
  metadata does not survive into native images (measured empty even with
  reachable subtypes), so `jjq-quarkus` resolves every family during
  augmentation and bakes the dispatch tables into the mapper producer
  (`Builder.registerPoly`/`registerKeys`); malformed families fail the
  build. JAX-RS providers accept `@JqType`/`@JqKeys` bases directly.
- Boxed scalar nullability matches Jackson/JSON-B: absent keys and explicit
  JSON nulls bind `null` for boxed targets (`Integer`, `Long`, `Double`,
  `Float`, `Boolean`, `Short`, `Byte`, `Character`, boxed array elements)
  on both the reflective and generated paths; primitives keep JVM
  zero-values and non-null inputs convert exactly as before. The annotation
  processor strips type-use annotations (e.g. bean-validation `@Pattern`)
  from every emitted or compared type name — components, creator
  parameters, adapter signatures, builder binders, any-setters — instead
  of generating invalid Java or misrecognizing members. The Hibernate
  `FormatMapper` supports exactly `JqValue` and `String` columns (raw JSON
  text both ways for `String`, e.g. native queries selecting jsonb
  aggregates); anything else fails fast instead of guessing a conversion.
- JAX-RS providers bind collections of mapped types (issue #152):
  homogeneous `Collection`/`Map`/`array` endpoints whose element/value
  type is `@JqMapped`/`@JqType`/`@JqKeys` (or `JqValue`) bind element-wise
  through the shared mapper with indexed failure paths; everything else
  keeps declining to the container default. Nested positions reuse the
  pre-registered family tables via a cache peek so native images never
  touch sealed permits reflection there either.
- New `jjq-quarkus/integration-tests` consumer application follows the core
  Quarkus HTTP test pattern: one `@QuarkusTest` contract reused by a packaged
  `@QuarkusIntegrationTest`. The 41 checks cover Quarkus REST and Classic
  RESTEasy, on JVM and native — including problem details, discriminator-as-field,
  many-to-one, and key-presence families modeled on h5m's notification and
  node configurations. The native profile is opt-in; the test app
  adds no manual model reflection registration and does not enable Hibernate
  or a Jackson/JSON-B engine. Includes local run instructions and is excluded
  from publishing.
- Compiled enum bindings remove member reflection from annotated-enum
  conversion: new `EnumBinding` seam (`registerEnum`, consulted on every
  enum path before reflective resolution), with Quarkus augmentation
  emitting direct accessor/creator calls plus baked wire-name fallbacks.
  Verified by execution of loaded bytecode, constant-pool assertions, and
  the unchanged behavior suite. Unsupported shapes (lenient enums,
  non-public members, generic creator args) keep the reflective fallback.
- `jjq-quarkus` generates its mapper producer with Gizmo2: the augmentation
  emits a CDI `@Singleton` bean whose producer method constructs every
  mapping and bridge with direct constructor calls (verified at the
  bytecode level to contain no reflective loading). The reflective
  recorder is deleted; missing generated mappings still fall back to
  runtime reflection with a build-time warning.
- `jjq-quarkus` registers bridge modules automatically: when
  `jjq-mapper-jackson` or `jjq-mapper-jsonb` are application dependencies,
  the deployment module resolves them from the application model and the
  recorder instantiates them directly (no ServiceLoader), so generated
  and reflective mappings honor the same annotations. Order is fixed
  (Jackson, then JSON-B) to match the annotation processor; native
  annotations keep precedence. New conversions still belong in the
  `jjq-mapper-*` modules.
- HTTP boundary defaults to strict parsing with 400s for bad input:
  both JAX-RS readers use `parseStrict` (malformed JSON, invalid UTF-8,
  duplicate keys, trailing content rejected) and map parse/bind failures
  to a container-free `JqBadRequestException` (truncated diagnostics,
  rendered as 400 by a scoped mapper); JSON `null` binds to null.
  New `quarkus.jjq.fail-on-unknown-properties` build-time flag (default
  false), applied once to the CDI mapper. Providers are registered as
  explicit CDI beans so the serving instances carry the shared mapper.
- New `jjq-quarkus` extension (issue #65, phases 1+2): Jandex discovery of
  `@JqMapped` types with generated mappings pre-registered on a CDI
  `@Singleton JqMapper`; RESTEasy Reactive providers picked up through
  standard `@Provider` scanning plus explicit serialiser entries;
  RESTEasy Classic providers registered explicitly; Hibernate
  `FormatMapper` wired when Jackson is absent. Tested against Quarkus
  3.40.1 (REST round-trip, mapper singleton sharing, Jackson-free JSON
  column persistence).
- Strict UTF-8 validation splits into a tiny scalar path and a bulk ASCII
  word-skip helper, each under the 325-byte hot-inline budget (strict 14MB
  parse +4%, strings/nested 1MB +5-8%, edge document −5%; tiny documents
  flat with inlining verified on both levels).
- Duplicate scan stays linear to 32 keys with a presized promoted set
  (−7% strict 14MB allocation, byte-exact across forks; latency flat on
  small, 1MB, and production guards).
- Digit loop no longer tracks overflow per digit (18 digits cannot overflow
  a long; the count gates reject longer runs): lenient u64 parse −12%,
  fresh end-to-end number paths −4 to −6%, strict edge document −6%, no
  regressions on small-int, conversion, or 1MB controls.
- Strict duplicate detection scans small objects linearly, promoting to a
  `HashSet` past 8 keys (single-key strict parse −32% with lower
  allocation; `KEEP_LAST` order and escaped-key equality unchanged,
  wide-object and 1MB controls flat). Objects that grew into scratch but
  finished small now copy out (a `KEEP_LAST` duplicate could otherwise leave
  reusable scratch storage in the finished object). Huge exponents no longer
  wrap the accumulator (`1e4294967296` matches `Double.parseDouble` like
  `1e999`, with long arithmetic in the magnitude gate). New end-to-end
  benchmark rows cover fresh parse→convert, parse→serialize, and
  numeric-add paths, pinning first-conversion cost at ~49 ns vs ~14 ns
  steady-state.
- Deferred beyond-long integers: the parser retains the normalized digit
  literal and converts only on first numeric access (strict u64 parse
  −41% overall, rendering −82%, conversions at parity in steady state;
  observably identical to the eager form, pinned by differential tests
  covering rendering, ordering, arithmetic, and Java conversion quirks)
- `toJavaObject` sizes the output map for the known entry count instead of
  taking the default 16-slot table (single-key conversions −4 to −5% with
  lower allocation; insertion order unchanged)
- Parser workspace tables go lazy: the per-parse scratch and schema-cache
  arrays allocate on first use instead of in the reader constructor
  (small-document parse −7 to −17% with lower allocation; sharing logic
  unchanged, large-document controls flat)
- Beyond-long integer literals take a specialized path: validated ASCII
  digits accumulate in base-1e18 `long` limbs instead of paying
  `BigDecimal`'s per-character dispatch (strict u64 parse −25% with a
  small allocation increase; small-integer and large-document controls
  unchanged)
- Large-number parsing and Java conversion check the signed-long range
  before narrowing instead of throwing and catching overflow exceptions;
  the parser's uncommon fallback uses a bounded per-thread character
  buffer instead of allocating a number String. Added focused small-number
  benchmarks and boundary tests for exactness, signed zero, and float provenance
- Duplicate-key policy for strict parsing: `ParseOptions.DuplicatePolicy`
  with `REJECT` (current) and `KEEP_LAST` (later value wins at the
  first-seen key position, serde/LinkedHashMap semantics) — lenient parsing
  keeps entries as-is, error text unchanged
- Float-literal shape on numbers: `JqNumber.isFloatLexed()` records whether
  the literal was float-spelled (`.`/`e`, or negative zero which binds as
  float) at parse time — metadata only, so rendering, equality, hashing,
  and `toJavaObject` are unchanged and adapters branch on it for int-vs-float
  typing; programmatic values carry no provenance
- Strict-mode lone surrogates: `\uD800`-style escapes fail fast unless
  paired (`\uD83D\uDE00` binds), in values and keys, with the usual
  positions — plus a documented contract that every malformed document
  surfaces exclusively as `IllegalArgumentException` (pinned by a
  fixed-seed fuzz test), so adapters catch-umbrella instead of matching
  messages; also fixed truncated arrays crashing with
  `ArrayIndexOutOfBoundsException` instead of failing (strict) or reading
  partial (lenient)
- Signed-zero and beyond-long number fidelity: `-0.0` parses to a distinct
  double-backed value (renders `-0`, binds as float) instead of folding to
  long `0`; integers beyond long stay exact end to end (`toJavaObject`
  yields `BigInteger` instead of wrapping); equality, sort, unique, and
  group_by stay numeric (`-0.0 == 0`); math builtins, `abs`,
  `floor`/`ceil`/`round`, `tonumber`, negation, and `min`/`max` match jq
  1.8.1 signed-zero behavior verbatim (verified against the binary)
- Configurable strict-parse options: `ParseOptions` with `maxDepth`
  (default 10000), BOM `STRIP`/`REJECT`, and raw-NUL `ALLOW`/`REJECT`
  policies on new `parseStrict(doc, options)` overloads — defaults match
  `parseStrict` exactly; escaped `\u0000` stays legal under REJECT
- Identity scope reuse: the per-operation scope object is kept per thread
  instead of reallocated (zero allocation on mapper entries without
  identity; no behavior change)
- java.time Phase C: `Year` (ISO strings plus whole numbers), `YearMonth`,
  `MonthDay`, `OffsetTime`, `ZoneId`, and `ZoneOffset` (ISO strings) —
  canonical ISO text on serialization (unlike Jackson's timestamp/array
  defaults, every form re-binds), fail-fast mismatches, nulls stay null,
  on reflection and generated paths (`Month`/`DayOfWeek` already work as
  plain enums; custom patterns stay limited to the original six types)
- Jackson/JSON-B annotations on accessors: `@JsonProperty` (rename,
  required, access), `@JsonAlias`, `@JsonInclude`, and `@JsonFormat`
  (pattern and shape) are now read from getters/setters when the field
  itself is unannotated (field placement wins); same for `@JsonbProperty`,
  `@JsonbTransient`, and `@JsonbNillable` through the JSON-B bridge.
  Also fixed POJO alias binding when only the alias key is present
  (the absent-key skip consulted the primary name alone)
- Number/boolean wire shapes: native `@JqFormat(shape)` plus Jackson
  `@JsonFormat(shape)` through the bridge — `STRING` quotes numbers and
  booleans on serialization (deserialization already binds quoted and bare
  forms, so shape is ser-side; quoted `BigDecimal` keeps its scale,
  integral doubles render `"3.0"`), on reflection and generated paths;
  `NUMBER` is the default form (no-op, other Jackson shapes ignored);
  explicit numeric forms fail fast at mapping creation (booleans stay
  booleans, no timestamp/enum-ordinal output, no shapes on `Optional`);
  native patterns stay date/time-only while bridged number/boolean
  patterns are moot and ignored (Jackson ignores them)
- Object identity: native `@JqId` plus Jackson `@JsonIdentityInfo`
  (property generators) through the bridge — repeated full objects dedup
  to one instance, scalar ids resolve to bound instances, repeats serialize
  as bare ids; records do dedup + backward refs (forward refs fail fast),
  POJOs register after the no-arg constructor so true cycles resolve;
  per-call scopes, fail-fast on missing/non-scalar/unknown ids, collections
  share the path; identity POJOs bind via reflection, generated records
  share the semantics
- Custom date/time patterns: native `@JqFormat` plus Jackson
  `@JsonFormat` through the bridge — pattern/timezone/locale per field
  on the six date/time types, root locale and UTC by default; patterns
  are strings-only, invalid patterns and non-temporal targets fail fast
  at mapping creation, on reflection and generated paths
- Naming, aliases, order: all 8 `JqNaming` strategies (existing
  separators normalize), native `@JqAlias` (first present wins, primary
  serializes, strict/any-setter aware) and `@JqOrder` (explicit wires
  plus alphabetic tail, serialization only) with Jackson
  `@JsonNaming`/`@JsonAlias`/`@JsonPropertyOrder` through the bridge
- Required properties: native `@JqRequired` plus Jackson
  `@JsonProperty(required)` through the bridge — absent keys fail naming
  the first missing one, on reflection and generated paths (records,
  POJOs, builders, creator params by wire); explicit nulls still bind,
  programs cannot prove presence (fail fast)
- JSON-B creators: `@JsonbCreator` with `@JsonbProperty` params through
  the bridge (delegating and properties, mirroring the Jackson subset)
- Builder binding: native `@JqBuilder` plus Jackson
  `@JsonDeserialize(builder)`/`@JsonPOJOBuilder` through the bridge
  (read reflectively, no new dependency) — Lombok style (empty prefix
  + factory) and `with`-prefix style, chained or void binders, builder
  defaults surviving missing keys; gaps fail fast at mapping creation
- Deserialization creators: native `@JqCreator` plus Jackson
  `@JsonCreator` through the bridge (`DELEGATING`/`PROPERTIES`/default
  modes, `@JsonProperty` params) — single unnamed parameters bind
  scalars, named parameters bind objects with validation running inside;
  records, POJOs (creator removes the no-arg requirement, setters bind
  the rest), reflection and generated paths alike
- Opt-in `failOnUnknownProperties` on the mapper builder (Jackson
  parity, default stays lenient): unknown keys fail as
  `Unrecognized field "z" for Point` pathed at the key, on reflection
  and generated paths; any-setters still consume unknowns, ignored
  properties never fail, polymorphic dispatch strips the consumed
  discriminator before delegating
- `java.time` in the mapper: `Instant`, `LocalDate`/`Time`/`DateTime`,
  `OffsetDateTime`/`ZonedDateTime`, `Duration`, `Period` — ISO-8601
  strings canonical both ways, epoch seconds accepted on deser for
  instant-like types (fractions carry nanos, at UTC) and `Duration`;
  unparseable text fails as shape mismatch, never leaked
  `DateTimeParseException`
- Arrays and wider collections in the mapper: `T[]` (reference and
  primitive) bind natively with exact element mapping, `LinkedList`,
  `Collection`/`Iterable`, `Queue`/`Deque`, `SortedMap`/`TreeMap` and
  custom impls (via no-arg constructor) bind by interface; top-level
  arrays serialize without a mapping
- JDK value types in the mapper: `BigInteger` (exact numbers of any
  magnitude, fractions/non-finite mismatch), `UUID`/`URI`/`URL`
  (strict string forms; relative refs bind `URI` but mismatch `URL`),
  on all paths — reflection, generated code (all 9 sites), `Optional`
  inners, `toJson`/`toJsonBytes` parity, null ternaries throughout
- Sealed polymorphism: `@JqType` on a sealed type dispatches deser on a
  discriminator property (default `"type"`, fail-fast on missing/unknown)
  and injects it on ser (values default to simple class names, `@JqName`
  on the subtype overrides); Jackson `@JsonTypeInfo` (`PROPERTY`+`NAME`)
  with `@JsonSubTypes`/`@JsonTypeName` works through the bridge with
  native winning; `List<Shape>` binds heterogeneously via `TypeToken`
- POJO field inheritance: `forClass` walks the superclass chain
  (subclass fields shadow inherited ones), closing the gap where
  subclass mappings silently dropped inherited fields
- Second-sighting key admission in the YAML parser: plain mapping keys
  reach the shared intern table only on repeat sighting (lookup-only
  byte probe plus a fixed lossy set, zero per-key allocation), so
  unique keys never allocate intern slots or pollute the table
  (maps-1mb parse -10%, repeat schemas unchanged, measured A/B 3 forks
  interleaved)
- Fused field collection (`COLLECT_FIELD`): `[.arr[] | .field]` and
  `[.arr[] | .["field"]]` resolve the positional index once and reuse
  it for all elements sharing the same keys array, instead of a full
  hash lookup per element (production 14MB `extractMetric` -84%,
  `iterateExtract` -62%, measured A/B 3 forks interleaved)
- Memoized output-cleanliness in `JqString`: repeated serialization
  skips the escape rescan for proven-clean strings (strings-1mb
  `toJsonString` -24%, flat -7%; object stays 32 bytes)
- `floor`/`ceil`/`round` preserve non-finite (and huge finite) doubles
  instead of saturating through a `long` cast (#142)
- YAML multiline quoted scalars gather in linear time (#159):
  the close check scans only each new chunk (prior quotes always
  pair up, appended chunks never end mid-escape) instead of
  re-copying and re-scanning the whole prefix per line
- JSON strings resume block scanning after escapes (#161): the
  escape remainder re-enters the SWAR quote/backslash scan per
  handled escape, with a density gate (scalar burst after 8
  consecutive hit-words) keeping escape-dense input at parity
- YAML block scalars keep indented `---`/`...` lines as content (#150):
  only column-0 markers terminate the scalar (YAML 1.2 §9.1.2/§8.1.1),
  matching SnakeYAML byte-for-byte; real column-0 markers still end
  the scalar and start a new document
- Non-finite coherence (follow-up to the incus-spawn report): `abs`
  and `divide` route through exact double arithmetic, Jackson/fastjson2
  conversions preserve via `Double`, and `decimalValue()` throws instead
  of silently yielding zero (audited: every other engine caller already
  special-cased); engine semantics otherwise unchanged
- Non-finite numbers mismatch for integral and decimal targets instead
  of silently binding 0 (jq never holds such values); doubles pass
  through exact, `null` serialization unchanged
- New `jjq-xml` module: jq over XML via JDK StAX straight into
  `JqValue` (no DOM tree), with xq-compatible mapping (`@attr`
  attributes, `#text` text, repeated siblings collapse to arrays,
  strings by default with opt-in JSON-number coercion that still
  keeps `001` a string). DOCTYPE and entity references are rejected,
  depth is capped; emission round-trips the common subset. Zero new
  dependencies; 27 tests pin mapping, hardening, and `JqProgram`
  interop (issue #169)
- CLI YAML input/output (issue #182): `--input-format`/`--output-format`
  `json|yaml` (defaults `json`, byte-identical when absent) over the
  existing engine — YAML input feeds every document through the filter
  per file and stream, `-s` collects documents, YAML output writes
  block style with `---` separators. `-r` still unwraps strings,
  `--indent N` sets the YAML width (1-10, spaces), `-c`/`--tab`/`-j`/`-S`
  stay JSON-output concerns. Malformed input fails cleanly with a
  non-zero exit instead of hanging (parse loops reject non-consuming
  input). Colors are opt-in only (`-C`, never automatic). End-to-end
  child-JVM tests with hang timeouts
- SQL/JSON path conformance (issue #73): PostgreSQL-error cases pass
  when jjq also fails (divergences stay skipped, never counted),
  absurdly nested paths fail clean instead of overflowing, and
  `$variables` bind through `variablesUsed` plus the jq environment
  (the old `'{"` substring flag skipped 70 object-input lines spuriously;
  `jsonb_path_query_array` covered too). Corpus 558 to 585 cases,
  skips 257 to 217, zero same-case masking
- Engine-free HTTP problem rendering (issue #176): `JqProblemWriter`
  renders byte-identically to the JSON-B serializer across 403/400/500
  with conditional registration, so engine-less runtimes keep working
- Async collection responses and boxed nulls (issue #178): the writer
  claims `Uni<List<…>>` (async unwrap; strict matching stays on the
  reader) and generated POJO mappings route boxed scalars through the
  null-preserving converter (explicit-null `Long`/`Integer` no longer
  bind 0)
- Getter-placed `@JsonInclude` honored in codegen (issue #179):
  field-then-getter lookup mirrors the runtime bridge
- Reader dispatch and width (issue #180): FNV-1a hashed field dispatch
  (−10 to −38% on dispatch cells, baseline cells unmoved) with
  build-time per-reader hashes; readers above 32 fields decode through
  small per-field helpers (a 64-field reader exceeded HotSpot's 8KB
  JIT compile limit and never compiled; smaller readers byte-identical);
  precomputed quoted key constants (−44% on the JMH bytes path,
  String path flat, plus an exotic wire-name escaping fix)
- Canonical-int fast path for render-compare (issue #129): admits only
  `0` and `-?[1-9][0-9]{0,18}` (time-neutral everywhere, allocation
  −4 to −6% across lenient/stream/strict)
- Strict-map duplicate fast path (issue #143): unchecked `put` once the
  scope seen-set admits the key, with merge-collision fallback preserving
  merge precedence exactly (strict maps-1mb +21.8%/−19.7% allocation to
  lenient parity)
- Sequence-item nested maps emit one level deeper (issue #181);
  the mixed fixture round-trips again
- Flow quoted escapes decode once, not twice (issue #183)
- Collection response shapes pinned in writer tests (issue #184)
- Lone-high-surrogate mis-pairing fixed in byte serialization
  (issue #185): a trailing high surrogate followed by any char paired
  with garbage instead of the documented 3-byte form; pinned by an
  exhaustive 65,536-char oracle test plus window-boundary strings
- Serialization scans immune to `charAt` profile pollution
  (issue #186): `getChars` scans, cleanliness memo fused into the
  escape run (one scan eliminated), length-tiered at 64 chars
  (bounded exposure below, immune chunks above). Primed full scans
  −12 to −57%, ASCII end-to-end ties or wins, allocations identical
- Experimental `jjq-vector` module, JDK-27-gated and strictly opt-in
  (issue #187): scalar fallback always present; escape-scan kernel at
  13.3x scalar on long-clean input with ties on dense and zero
  allocation delta. A staged structural-indexer follow-up was stopped
  on evidence (multibyte validation floor). Absent from JDKs below 27
  and from releases built on them
- Experimental scalar structural indexer groundwork in core: retained
  `int[]` plus count contract mirroring the native split, with
  differential tests and twitter.json comparison rows

## [0.2.3] - 2026-10-11

- YAML float fidelity (#138-#140, from the emitter round-trip audit):
  exact decimals via BigDecimal (22-digit precision survives, dotless
  exponents stay float, trailing forms stable), lone surrogates escape
  instead of corrupting to replacement characters on reparse
- Empty values in sequence items no longer swallow following siblings:
  the nested-block lookup uses the key column, not the outer indent (#134)
- Scalar↔scalar coercion, jq-leaning on conflict (#135, #133): valid
  numeric strings bind (`"42"`->42, was 0), garbage and booleans throw
  for numeric targets (jq `tonumber` rejects them), fractions and
  out-of-range magnitudes throw for integral targets (no silent
  truncation/wrapping), number->char by code point, multi-char->char
  throws, `BigDecimal` parses strings; unified across reflection and
  generated paths (empty string throws, documented)
- Parity policy recorded (mapper Rosetta docs): jq for language behavior,
  Jackson for binding, jq wins on conflict; NaN/Infinity serialize as
  `null` (no jq analog; Jackson literals unreadable here, #136)
- Root-level binding mismatches (empty path) report the first content
  line instead of no position (#130 comment)
- Malformed UTF-8 is rejected with line info on byte entry points (#131):
  new `Utf8.validate` primitive, `parseStrict(byte[])` throws, YAML
  stream/file loading throws naming file and line; lenient `parse`
  keeps replacement behavior
- Release profile strips legacy `.woff` fonts from javadoc jars (keep
  `.woff2`): ~4.2MB -> ~1.8MB per module against the Central size limit
- `parseStrict` rejects duplicate object keys with key and position (#132);
  lenient `parse` keeps both entries (documented)

## [0.2.2] - 2026-10-11

- Mapper type errors, follow-ups to #84-#86 (incus-spawn adoption, #128):
  strict boolean coercion unified across paths (`"true"`/`"false"` bind,
  other strings throw; numbers follow the zero rule), generated
  record/POJO mappings reject scalar input like the reflection path,
  structured `pathSegments()` plus user-facing `displayPath()`, and
  source lines on YAML binding failures (`... at line 3`, best-effort).

- Strict JSON parsing in `parseStrict` (opt-in, #127): rejects trailing
  commas, missing values, truncated input, non-canonical numbers, unknown
  literals (`NaN`/`Infinity`) and invalid string escapes, with line/column
  positions; `parse` keeps its lenient contract byte-identical (verified by
  A/B: no hot-path regression). New `parseStrict(byte[])` overload.
- YAML binding keeps plain-scalar source text for `String` targets
  (`0022` stays `"0022"`, #126); the tree stays typed.
- Release workflow heals profile-gated module version drift itself
  (release pushes never trigger CI, so the ci.yml guard is blind to them).

## [0.2.1] - 2026-10-10

Follow-up fixes since 0.2: Jackson parity for FLOW arrays, two missing
YAML escapes, and a construction quadratic for wide objects.

### Correctness

- FLOW arrays render elements at the array's depth, not depth+1
  (Jackson `INDENT_OUTPUT` parity, #124)
- YAML double-quoted `\L`/`\P` escapes (U+2028/U+2029, #125)

### Performance

- `JqObject.Builder` duplicate check goes hash-indexed past 32 keys:
  50K-key builds 1.8s -> 9ms; wide-doc YAML parse 2.5s -> 16ms

### Build and docs

- Width-coverage benchmarks: `JqObjectBuildBenchmark` (100-50K widths),
  `wide-*.json` fixtures in the parse comparison
- Profile-gated modules (benchmark, examples) re-aligned to the root
  version, plus a post-release alignment check in `release.yml`
  (release pushes never trigger CI, so the ci.yml guard is blind to them)
- Release profile strips legacy `.woff` fonts from javadoc jars (keep
  `.woff2`): ~4.2MB -> ~1.8MB per module, ~28MB saved per release against
  the Central publishing size limit

## [0.2] - 2026-10-10

65 commits since 0.1.12. Headline: `jjq-yaml` goes zero-dependency with a
native byte parser (roughly 2-3x faster than SnakeYAML, ~4x less
allocation, 92% suite conformance), the mapper/processor backlog is
cleared with native replacements for the remaining Jackson annotations,
and a deserialization perf round cuts shaped-data binding up to ~7x.

### YAML (jjq-yaml): native parser, zero dependencies

- Hand-rolled byte parser (block/flow/scalars/anchors/multi-doc, #92):
  roughly 2-3x faster than SnakeYAML with ~4x less allocation
- YAMLTestSuite conformance 48% -> 92% (371/402, #93)
- SnakeYAML dropped to test scope; native block-style emitter (#94)
- Allocation follow-ups: byte spans + deferred scalars (#96), scan/strip
  reductions (#98), shared map-key arrays + deferred seq/doc values
  behind a JSON-clean gate (~43% lower B/op, #99)
- Explicit `?` block mapping keys (#97)
- New `YamlMapper` facade: checked-exception YAML <-> POJO databind (#117)

### Data binding backlog (jjq-mapper, jjq-mapper-processor, #100-#122)

- `@JqConverter` mirror resolution + POJO converter codegen (#100);
  `TypeToken` for generic fields incl. typed Map values (#101); `SET`
  binding mirroring `LIST` (#102); bridge renames + quoted extraction
  programs (#103); private-field fallback (#104); bridge method-form
  any-getter/setter (#105); `Object` fields via `toJavaObject` (#106);
  inherited any-methods (#107); guard fixes (#108, #109); converter
  constructibility validation (#110)
- Native Jackson replacements: `@JqName` on fields and enum constants
  (#111, #112), `@JqAccess` bind direction (#113), `@JqVisibility`
  getter control (#114), `@JqEnum` lenient parsing (#121),
  `@JqAdapter` static-method converters (#120)
- 0.2 scope: boxed NON_DEFAULT parity, HashSet fidelity, interface
  any-methods, sorted/enum sets; guard-read hoisting (#115); shared
  converter instances (#116)
- Jackson Rosetta mapping table + javadoc cross-references

### Deserialization performance

- Generated pre-parsed binding now ~28x Jackson 3 (simple record 8 vs
  228 ns, nested 12 vs 342 ns); end-to-end `byte[]` binding up to 2x
  (list 474 vs 940 ns). JMH, 3 forks, JDK 25.0.4 Temurin.
- Single-lookup `tryGet` POJO deserialization in codegen (~2x)
- Positional fast paths on shaped data: records 4-8x, POJOs ~7x
- Single-entry last-hit mapping cache: same-type 10-field -16%,
  20-field -5%, skewed 3:1 mix -5% (strict alternation +5%, pathological)
- Lazy builtin instantiation: 195 -> 0 hidden classes on the
  builtin-free path, no throughput regression
- Identity-first key lookups with canonicalization

### New public APIs

- `JqValue` opt accessors `pathText`/`pathBoolean`/`pathLong`/`pathInt` (#118)
- `JqValue.asDisplayText`/`size()` defaults (#119)
- `PrettyPrintOptions` for `toPrettyJsonString`: Jackson `INDENT_OUTPUT`
  spacing preset plus terminal-safe `STRICT` escaping (#123)

## [0.1.12] - 2026-09-14

62 commits since 0.1.11. Headline: generated data binding is 11-15x faster
than Jackson 3 on deserialization with 16x less allocation, and direct
serialization paths (`appendJson`/`appendJsonBytes`) bypass the `JqValue`
tree entirely.

### Data binding (jjq-mapper, jjq-mapper-processor)

- Generated `appendJson` writes fields straight to the output buffer:
  3-field record 177 -> 92 ns/op (-48%), 360 -> 120 B/op (-67%)
- Generated `appendJsonBytes` writes UTF-8 straight to a byte buffer:
  3-field record 218 -> 179 ns/op (-18%), 424 -> 184 B/op (-57%)
- Nested records recurse into generated emitters instead of building inner
  trees: nested String 145 -> 85 ns/op (-41%), nested bytes 192 -> 173 ns/op
- Pre-cached `asSpreader` constructor handle eliminates ~200 B/call of JDK
  `MethodHandle` machinery: reflection deserialization 93 -> 37 ns/op (-60%)
- Positional-first field matching and indexed `JqObject` access
  (`keyAt`/`valueAt`): reflection deserialization down another 14-21%
- `putUnchecked` builder path, `get()`-first mapping cache, interned field
  names, hoisted `resolveKind` in generated list conversion
- New modules: `jjq-yaml` (parse/emit/query YAML via SnakeYAML),
  `jjq-mapper-jackson` and `jjq-mapper-jsonb` annotation bridges,
  `AnnotationBridge` SPI
- New annotations: `@JqInclude`, `@JqNaming`, `@JqConverter` + `ValueConverter`
- POJO support (`@JqMapped` classes with no-arg constructor + accessors)
- Correctness: `char`/`Character` support everywhere, `Optional` scalar
  types, null-safe generated code for all boxed/reference fields
- New public core APIs: `JqObject.keyAt`/`valueAt`/`putUnchecked` overloads,
  `BytOutput` (public), `JqValues` buffer management and `appendJson*` helpers

### Parser

- Char-path parser gained schema cache and per-depth scratch buffers
  (allocation parity with the byte path on large documents)
- `parse(String)` always delegates to the byte path: 14MB production
  document 46.6 -> 20.2 ms/op (-57%)
- Multiplicative hash mixing in `JqObject` hash index

### SQL/JSON path converter (jjq-jsonpath, h5m#322, jjq#80, jjq#81)

- Backslash escapes in keys (`$.result.cpu\-masters` -> `.["cpu-masters"]`)
- Filter field fixes (hyphen, string escaping, `@.*`), filter semantics
  (single-operand `!`, type-directed strict input), slice/union fixes
  (off-by-one, `last` handling, non-integer arms), literal `replace`,
  `exists()` extensions, `appendJson`-aware `like_regex` flag handling
- Conformance 123 -> 127 passing of 558 (zero regressions by skip-set diff)

### Build and docs

- Horreum-style release automation: `release.yml` workflow publishing to
  Maven Central via `maven-release-plugin` (validated with dry run)
- Full README overhaul: fixed contradictions, documented all new APIs,
  refreshed every benchmark table, new `jjq-fastjson2` README
- Javadoc warnings eliminated on the public API surface
- `JqMappedMessageBodyReader`/`Writer` for Jakarta REST use the direct paths

## [Unreleased] - 0.1.3

### Performance
- Cache `VirtualMachine` per thread in `JqProgram` — eliminates 67+ object
  allocations per `apply()`/`applyAll()` call via `ThreadLocal` reuse
- Extend fused iteration to support `[.field[].a.b]` patterns — covers 30%
  of real h5m production expressions that previously used FORK/BACKTRACK
- Cache `LazyObjectMap.keySet()` — returns cached immutable set on repeated
  calls, biggest impact on `JqValue.compareTo()` during sort operations
- Replace `computeIfAbsent` capturing lambdas with explicit `get`+`put` in
  `ensureFullyConverted()` for both Jackson and fastjson2 adapters
- Add identity passthrough in `JacksonJqEngine` — returns original `JsonNode`
  directly when the jq filter passes input through unchanged
- Optimize built-in JSON parser: mutable reader state instead of `int[]`
  indirection, fast-path string parsing via `substring()` for no-escape
  strings, direct integer parsing into `long` accumulator
- Optimize JSON serialization: bulk segment appending in `escapeJson`,
  skip `StringBuilder` for strings without escaping, pre-sized array buffers
- Adaptive lazy-vs-eager object threshold (default 16 fields) in Jackson adapter

### Internal
- Added JMH benchmarks for `JqProgram.apply()` path and h5m production
  patterns (`vm_collectIterateField`, `prog_*` benchmarks)
- Fixed `JjqAllocBenchmark.chainedPipe` crash (was iterating wrong field)

## [0.1.2] - 2026-05-14

## [Unreleased] - 0.1.1

### Compatibility
- Fixed 8 upstream jq test failures, improving compatibility from 95.5% to 96.7% (491/508 tests passing, 17 skipped)

### Performance
- Reduced allocations in collect-iterate by using raw `JqValue[]` arrays
- Simplified API and reduced allocations in value serialization

### Internal
- Reduced code duplication across Lexer, VM, Evaluator, and BuiltinRegistry

## [0.1.0] - 2026-03-19

Initial release.

- Pure Java jq engine with zero dependencies (jjq-core)
- Bytecode-compiled VM with optimized dispatch
- 95.5% upstream jq test compatibility (485/508 tests)
- 466 conformance tests
- fastjson2 integration module (jjq-fastjson2)
- Jackson databind integration module (jjq-jackson)
- CLI with GraalVM native-image support
- JSONL/NDJSON and multi-input API
- Apache License 2.0
