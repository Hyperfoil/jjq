# jjq Benchmarks: Quarkus Super Heroes A/B, Parser & Query Performance

End-to-end HTTP A/B results comparing `jjq-quarkus` against Quarkus 4's default
Jackson 3 (`quarkus-rest-jackson`) on `rest-heroes`, alongside JMH benchmarks
for JSON parsing, jq query execution, and Java record/POJO binding — plus step-by-step
instructions to reproduce every measurement.

---

## 1. Test Environment

| Component | Version / Spec |
|---|---|
| CPU | AMD Ryzen 7 7800X3D (8 cores / 16 threads, Zen 4) |
| OS | Fedora 44, Linux 7.2.9 |
| JVM | Eclipse Temurin 27 (also verified on Temurin 25.0.4 LTS) |
| Framework | Quarkus 4.0.1 (`rest-heroes`) |
| Baselines | `quarkus-rest-jackson` (Jackson 3.x defaults), Jackson 3.2.3 (JMH) |
| jjq | `0.2.5-SNAPSHOT` (`jjq-core`, `jjq-mapper`, `jjq-quarkus`; scalar unless noted) |
| Load driver | Hyperfoil 0.30 (`qDup` 0.11.2 via `superheroes-automation`) |
| Profiler | async-profiler 4.6 (`-e cpu -i 1ms`, JFR + `jfrconv --norm --diff`) |

All Super Heroes HTTP runs pin the SUT container to **2 dedicated physical cores**
(`--cpuset-cpus 6,7`, `-Xms1g -Xmx1g`), disable OpenTelemetry
(`QUARKUS_OTEL_SDK_DISABLED=true`), force root and app logging to `INFO`
(0 `DEBUG` lines verified), and use `MockHeroService` (`-Dheroes.mock-db=true`)
so profiles isolate REST + JSON with no database queries in the request path.

---

## 2. Quarkus 4 `rest-heroes` A/B: `jjq-quarkus` vs Jackson 3

### 2.1 Real payload (`GET /api/heroes`, 100 seeded heroes, ~81 KB JSON)

`MockHeroService` is seeded with the exact 100 heroes from
`rest-heroes/deploy/db-init/initialize-tables.sql` (`rest-heroes-100.tsv`):
~81,163 bytes per response, `picture` avg 121 chars, `powers` avg 597 chars
(max 3,766 chars).

#### Fixed rate: 10,000 req/s for 60 s (identical work: ~599k requests each)

| Metric (60 s steady phase) | Jackson 3 (default) | jjq-scalar | Delta |
|---|---:|---:|---:|
| Sustained throughput | 9,989 req/s | 9,988 req/s | 0 errors / 0 timeouts on both |
| Mean latency | 584 µs | **132 µs** | **−77%** |
| p50 / p90 latency | 268 / 1,180 µs | **97 / 187 µs** | **−64% / −84%** |
| p99 / p99.9 latency | 5.28 / 13.30 ms | **0.44 / 7.90 ms** | **−92% / −41%** |
| **Total JVM CPU** (asprof 1 ms) | 63,856 samples | **22,846 samples** | **−64.2%** |
| CPU per 1k requests | 106.53 samples | **38.11 samples** | jjq uses **36%** of Jackson's CPU |
| Serialization share of CPU | 68.6% | 49.7% | |

#### Max throughput: closed-loop, 64 concurrent users, 60 s

| Metric (60 s `maxThroughput` phase) | Jackson 3 (default) | jjq-scalar | Delta |
|---|---:|---:|---:|
| **Max throughput** | 16,154 req/s | **39,918 req/s** | **+147% (2.47×)** |
| Mean latency at max | 3.96 ms | **1.60 ms** | −60% |
| p50 / p90 latency at max | 3.80 / 4.69 ms | **1.98 / 2.26 ms** | −48% / −52% |
| p99 / p99.9 latency at max | 7.90 / 10.75 ms | **4.05 / 6.09 ms** | −49% / −43% |

- At 39,918 req/s × 81 KB (~3.2 GB/s over loopback), `mpstat` confirms both SUT
  cores are saturated (~61.6% usr + ~27.5% sys + ~10.5% network softirq per core,
  0.1% idle). Independent `wrk.sh` runs confirm the same ceiling (39,972 req/s).
- On **GraalVM CE Native Image 25.0.4.1.1** (2 CPUs, same 81 KB payload), jjq's
  scan-only + bulk `String.getBytes` escape path (#224) improved native HTTP
  throughput from 15,720 to **19,627 req/s (+24.9%)**.

### 2.2 Synthetic short-string payload (`GET /api/heroes`, ~16 KB JSON)

With synthetic 7–31 char fields (`"Hero N"`, `"Power set N for benchmarking"`),
fixed 30,000 req/s for 20 s steady (0 errors on both):

| Metric (20 s steady phase) | Jackson 3 (default) | jjq-scalar | Delta |
|---|---:|---:|---:|
| Sustained throughput | 29,921 req/s | 29,958 req/s | 0 errors / 0 timeouts |
| Mean latency | 202 µs | **131 µs** | **−35%** |
| p50 / p90 / p99 | 76 / 244 µs / 3.34 ms | **52 / 128 µs / 1.69 ms** | **−32% / −48% / −49%** |
| **Total JVM CPU** (asprof 1 ms) | 16,818 samples | **10,670 samples** | **−36.6%** |
| CPU per 1k requests | 28.09 samples | **17.80 samples** | jjq uses **63%** of Jackson's CPU |

### 2.3 Why jjq pulls ahead on Quarkus REST

1. **Compile-time generated mappings (`jjq-mapper-processor`)** write fields
   directly to `ByteOutput` with pre-encoded `"key":` / `,"key":` byte arrays —
   no reflection, no `BeanPropertyWriter` indirection, no per-element type lookup.
2. **Single-copy pooled Netty `ByteBuf` (`JjqServerMessageBodyWriter`)** writes
   the serialized JSON straight into a pooled direct buffer with exact
   `Content-Length` (zero `byte[]` response copy, no chunked encoding overhead).
3. **512-byte `char[256]` clean-ASCII scan + bulk copy (`ByteOutput`)** scans
   strings without per-char byte stores and bulk-copies `>= 16`-char ASCII runs
   via `String.getBytes`, while keeping `< 16`-char strings fused in the scan
   loop (avoiding `arraycopy` stub calls on JDK < 27 Zen 4, JDK-8376794).
   Fusing `writeJsonString` above C2's `FreqInlineSize` (325 B) prevents
   generated mappers from over-inlining one escape loop per String field and
   spilling loop state.

### 2.4 Quarkus REST JSON-B (`quarkus-rest-jsonb` + `jjq-quarkus`) vs Yasson & Jackson 3

Measured on the same `rest-heroes` setup (Quarkus 4.0.1, `MockHeroService`,
Temurin 27, 2 dedicated SUT cores, 0 errors across all runs) using `jjq 0.3.1`
as a zero-code drop-in replacement for Eclipse Yasson behind standard
`quarkus-rest-jsonb` (all **42/42** Jakarta JSON-B 3.0.4 TCK classes passing,
no `@JqMapped` annotations or model changes required).

#### Stage 1 — Clean host runs (before direct-buffer/codegen JSON-B REST providers)

Even when still going through Quarkus's default `JsonbMessageBodyWriter`/`Reader`
(`OutputStream`/`InputStream`) and reflective `ClassMapping`, swapping Yasson
for `jjq-jsonb` (`b72e3ecb`) beat both Yasson and Jackson 3:

| Workload | Variant | Req/s | vs Yasson | vs Jackson 3 | Mean | p50 | p90 | p99 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| `get-all-heroes-max` (81 KB, 64u, 60 s) | Eclipse Yasson (`rest-jsonb`) | 13,630 | 1.00× | 0.87× | 4.69 ms | 5.08 ms | 6.06 ms | 10.09 ms |
| `get-all-heroes-max` (81 KB, 64u, 60 s) | Jackson 3 (`rest-jackson`) | 15,637 | 1.15× | 1.00× | 4.09 ms | 3.85 ms | 4.69 ms | 7.93 ms |
| `get-all-heroes-max` (81 KB, 64u, 60 s) | **jjq JSON-B** (pre-codegen) | **28,596** | **2.10×** | **1.83×** | **2.24 ms** | **2.13 ms** | **2.70 ms** | **4.42 ms** |
| `get-all-heroes-max` (81 KB, 64u, 60 s) | jjq native REST (`0.3.1`) | **40,634** | **2.98×** | **2.60×** | **1.57 ms** | **1.65 ms** | **2.11 ms** | **3.42 ms** |
| `put-all-heroes-max` (100 heroes, 30 s) | Jackson 3 (`rest-jackson`) | 15,150 | — | 1.00× | 2.11 ms | 1.88 ms | 3.16 ms | 5.73 ms |
| `put-all-heroes-max` (100 heroes, 30 s) | **jjq JSON-B** (pre-codegen) | **16,049** | — | **+5.9%** | **1.99 ms** | **1.77 ms** | **2.98 ms** | **5.64 ms** |
| `post-hero-max` (1 hero, 32u, 30 s) | Jackson 3 (`rest-jackson`) | 81,541 | — | 1.00× | 0.391 ms | 0.262 ms | 0.440 ms | 3.277 ms |
| `post-hero-max` (1 hero, 32u, 30 s) | **jjq JSON-B** (pre-codegen) | **82,251** | — | **+0.9%** | **0.388 ms** | **0.250 ms** | **0.414 ms** | **3.260 ms** |

#### Stage 2 — Direct Netty `ByteBuf` + build-time Gizmo 2 JSON-B codegen (`0.3.1`, `509a9f86`)

Adding `JjqJsonbServerMessageBodyWriter`/`Reader` (direct pooled Netty `ByteBuf`
+ zero-copy Vert.x request slices) and `JsonbBytecodeGenerator` (`*_JjqJsonbMapping`
+ `*_JsonbDirectReader`, automatically deactivated if a `JsonbConfigCustomizer`
alters default semantics) closed the remaining gap to native `jjq-quarkus` REST
(back-to-back paired runs on a moderately loaded host; compare relative ratios):

| Workload | Variant | Throughput | Mean | p50 | p90 | p99 | vs Jackson 3 |
|---|---|---:|---:|---:|---:|---:|---:|
| `get-all-heroes-max` (2-run avg, 64u, 60 s) | Jackson 3 (`rest-jackson`) | 14,524 req/s | 4.40 ms | 4.28 ms | 6.41 ms | 9.27 ms | baseline |
| `get-all-heroes-max` (2-run avg, 64u, 60 s) | **jjq JSON-B** (`0.3.1`) | **37,094 req/s** | **1.72 ms** | **1.87 ms** | **2.98 ms** | **4.48 ms** | **2.55× (+155%)** *(~2.9× Yasson)* |
| `put-all-heroes-max` (100 heroes, 30 s) | Jackson 3 (`rest-jackson`) | 13,670 req/s | 2.34 ms | 1.94 ms | 3.62 ms | 6.88 ms | baseline |
| `put-all-heroes-max` (100 heroes, 30 s) | **jjq JSON-B** (`0.3.1`) | **14,935 req/s** | **2.14 ms** | **1.77 ms** | **3.23 ms** | **6.29 ms** | **+9.3%** |
| `post-hero-max` (1 hero, 32u, 30 s) | Jackson 3 (`rest-jackson`) | 75,538 req/s | 0.422 ms | 0.268 ms | 0.514 ms | 3.359 ms | baseline |
| `post-hero-max` (1 hero, 32u, 30 s) | **jjq JSON-B** (`0.3.1`) | **75,758 req/s** | **0.420 ms** | **0.274 ms** | **0.508 ms** | **3.310 ms** | **+0.3%** *(parity)* |

- On response-heavy `GET /api/heroes`, `quarkus-rest-jsonb` + `jjq-quarkus` jumps
  from **1.83× → 2.55× Jackson 3** (`~2.9×` Yasson), landing within **~1.8%** of
  native `jjq-quarkus` REST (`2.60×`) with zero changes to standard JSON-B models.
- On `PUT` (100 heroes) and single-hero `POST`, Bean Validation, MapStruct, and
  HTTP framing dominate total request cost, leaving `+9.3%` on `PUT` and parity
  on `POST`.

---

## 3. Small-Object Serialization (< 1 KB) & Hero-List JMH

JMH (`JqMapperBenchmark`, 3 forks, 5+5 iterations, `-prof gc`, pinned CPU 6,
ns/op, lower is better):

| Benchmark (payload size) | jjq generated (T27) | Jackson 3 (T27) | jjq speedup | jjq generated (T25) | Jackson 3 (T25) |
|---|---:|---:|---:|---:|---:|
| `ser_simple` (~60 B, 5 fields) | **77–89 ns** | 189 ns | **2.1–2.5×** | **79.3 ns** | 196.0 ns |
| `ser_nested` (~150 B, nested record) | **60.4 ns** | 171.6 ns | **2.8×** | **61.2 ns** | 167.0 ns |
| `ser_nestedPojo` (~150 B, nested POJO) | **59.4 ns** | 183.6 ns | **3.1×** | **62.1 ns** | 171.4 ns |
| `ser_enums` (~110 B) | **42.8 ns** | — | — | **50.6 ns** | — |
| `ser_collections` (~500 B) | **120.6 ns** | — | — | **116.7 ns** | — |
| `ser_order` (~300 B, list of items) | **219–248 ns** | — | — | **192.5 ns** | — |
| `ser_heroList` (16 KB, 100 mock heroes) | **8,918 ns** *(vector: **6,936 ns**)* | — | — | **9,244 ns** | — |
| `ser_heroListReal` (81 KB, 100 real heroes) | **27,858 ns** *(vector: **18,490 ns**)* | — | — | **27,703 ns** | — |

On sub-1 KB objects, jjq allocates **96–144 B/op** (just the returned `byte[]`)
vs Jackson 3's **608–664 B/op**, and maintains a **2.1–3.1×** latency advantage
on both Temurin 27 and Temurin 25.

### 3.1 Zero-Allocation 512-bit SIMD Escaping (`jjq-vector`, JDK 27+)

When the optional `jjq-vector` module is on the classpath with
`--add-modules jdk.incubator.vector`, `ByteOutput` dispatches strings `>= 16`
chars (both single-window `<= 8192` and multi-window `> 8192`) to
`VectorEscapeCopyKernel.escapeChars` (`ShortVector.SPECIES_512` →
`ByteVector.SPECIES_256` on AVX-512; `SPECIES_256` → `SPECIES_128` on AVX2)
directly over the retained `char[8192]` scratch — **zero intermediate heap
allocation**, no `String.getBytes(UTF_8)` copy, and SIMD resumption after ASCII
escapes and sparse non-ASCII characters (`37f65e0c`).

Temurin 27 JMH (3 forks, `-prof gc`, pinned CPU 6, Ryzen 7 7800X3D AVX-512):

| Benchmark | Scalar | Old `jjq-vector` (`getBytes`) | Zero-alloc 512-bit | vs Scalar | Alloc/op |
|---|---:|---:|---:|---:|---:|
| `ser_heroListReal` (81 KB, interleaved) | 30.3 µs | 21.4 µs (155.8 KB) | **18.5 µs** | **−39.0%** | **81.2 KB** (−47.9%, +0 B) |
| `ser_heroList` (16 KB, interleaved) | 9.93 µs | 6.94 µs | **6.94 µs** | **−30.1%** | **16.1 KB** (+0 B) |
| ASCII clean `64` / `100` chars | 60.2 / 69.5 ns | 79.9 / 94.1 ns | **44.0 / 50.8 ns** | **−26.8% / −26.9%** | **80 / 120 B** (−50%, +0 B) |
| ASCII clean `512` / `2048` / `8192` | 178 / 725 / 3,091 ns | 112 / 472 / 2,540 ns | **105 / 344 / 1,866 ns** | **−40% to −53%** | **−50%** (+0 B) |
| ASCII clean `16384` (multi-window) | 15,074 ns | 3,839 ns | **3,418 ns** | **−77.3%** | **16.4 KB** (−50%, +0 B) |
| ASCII 1% escapes `512` / `2048` / `8192` / `16384` | 676 / 2,696 / 11,009 / 21,866 ns | 480 / 2,085 / 13,208 / 26,211 ns | **260 / 1,043 / 5,393 / 9,764 ns** | **−51% to −62%** | **−50%** (+0 B) |
| ASCII 10% escapes `100` / `512` / `2048` / `8192` | 294 / 1,380 / 5,512 / 22,153 ns | 281 / 1,034 / 4,223 / 22,330 ns | **232 / 898 / 3,503 / 17,332 ns** | **−21% to −37%** | **−50%** (+0 B) |
| Mixed 40% UTF-16 `8192` (0% / 1% esc) | 35.1 / 43.7 µs | 41.3 / 53.7 µs (50.7 KB) | **35.9 / 45.0 µs** | tie (+2–3%) | **13.1 KB** (4× less) |

---

## 4. Overall JSON Parser, Query & Data-Binding Performance

Measured with JMH (3 forks, 5+5 iterations, Jackson 3.2.3).

### 4.1 JSON Parsing (`byte[]` inputs, Temurin 27, lower is better)

Baseline 1 MB + 14 MB comparison vs Jackson 3.2.3 (before `3ce82fac`):

| Input | jjq (`byte[]`) | Jackson 3 (`byte[]`) | jjq speedup |
|---|---:|---:|---:|
| flat 1 MB | **1.80 ms** | 3.03 ms | **1.7×** |
| strings 1 MB | **0.78 ms** | 2.00 ms | **2.6×** |
| numbers 1 MB | **1.84 ms** | 3.58 ms | **1.9×** |
| nested 1 MB | **1.50 ms** | 2.84 ms | **1.9×** |
| **Production 14 MB** (`3ce82fac`) | **4.59 ms** *(strict: **5.41 ms**)* | 23.69 ms | **5.2×** *(strict: **4.4×**)* |

With speculative word-level `KeyShape` matching, reader-cached L1 intern lookup,
fused `Utf8.validateNoNul`, plain-integer fast exit, and 1-compare strict
literals, the 14 MB production document drops from `12.98 ms` to
**4.6–4.8 ms/op (~3.0 GB/s)** lenient and from `13.09 ms` to
**5.4–5.5 ms/op (~2.55 GB/s)** with full strict UTF-8 + NUL + duplicate-key +
grammar validation.

100 KB `JsonParseComparisonBenchmark` (Temurin 27, 3 forks, `-prof gc`):

| Structure (100 KB) | jjq lenient | jjq strict | Alloc vs pre-`3ce82fac` |
|---|---:|---:|---:|
| `strings` | **53.7 µs** (−34.0%) | **58.3 µs** (−35.3%) | 279 → **223 KB** (−20.1%) |
| `nested` | **129.8 µs** (−18.6%) | **125.6 µs** (−30.5%) | 628 → **373 KB** (−40.6%) |
| `flat` | **129.5 µs** (−19.3%) | **149.3 µs** (−16.3%) | 523 KB |
| `numbers` | **140.8 µs** (−27.0%) | **138.8 µs** (−34.4%) | 548 → **471 KB** (−14.0%) |
| `wide` | **189.2 µs** (−20.5%) | **323.9 µs** (−13.2%) | 550 / 677 KB |

### 4.2 Tree Serialization (Temurin 25.0.4, ms/op, lower is better)

| Input | jjq | Jackson 3 | jjq speedup |
|---|---:|---:|---:|
| flat 1 MB | **1.77 ms** | 2.00 ms | **1.13×** |
| strings 1 MB | **0.88 ms** | 1.55 ms | **1.76×** |
| numbers 1 MB | **2.09 ms** | 2.92 ms | **1.40×** |
| nested 1 MB | **1.61 ms** | 2.37 ms | **1.47×** |
| **Production 14 MB** | **12.2 ms** | 18.2 ms | **1.50×** |

### 4.3 Query Execution on 14 MB Production Document (351K nodes, Temurin 27)

#### Pre-parsed queries (`JqProgram.apply(JqValue)`)

| Query | Expression | Time | Allocation |
|---|---|---:|---:|
| Top-level field | `.user` | **1.6 ns** | **0 B** |
| Deep field (4 levels) | `.autobench_workload.data[0].results` | 46 ns | **0 B** |
| Deep field (5 levels) | `.autobench_workload.data[0].results.autobench_results` | 56 ns | **0 B** |
| Keys (127-key object) | `.data[0].pcp_time_series[0] \| keys` | 62 ns | **0 B** |
| Array length | `.data[0].pcp_time_series \| length` | 52 ns | **0 B** |
| Object construction | `{user, uuid, run_id, start_time, end_time}` | 81 ns | 112 B |
| Iterate + extract | `[.stressng_workload.data[] \| .sample_uuid]` | 51 ns | 64 B |
| Extract metric (502 entries) | `[.pcp_time_series[] \| .["mem.util.used"]]` | 1.5 µs | 2.1 KB |

#### On-demand extraction directly from raw bytes (`JqProgram.apply(byte[])`)

Skips unreferenced subtrees without building a `JqValue` tree:

| Query | Eager `parse` + `apply` | `apply(byte[])` | Speedup | Allocation |
|---|---:|---:|---:|---:|
| `.user` | 10.6 ms | **0.014 µs** | **734,000×** | 12.08 MB → **32 B** |
| `{user, uuid, run_id, start_time, end_time}` | 10.7 ms | **0.14 µs** | **77,000×** | 12.08 MB → **240 B** |
| `.rhivos_config \| {build, model, kernel, architecture}` | 10.4 ms | **22 µs** | **465×** | 12.08 MB → **209 B** |
| `[.stressng_workload.data[] \| .sample_uuid]` | 10.2 ms | **109 µs** | **93×** | 12.08 MB → **342 B** |
| `[.pcp_time_series[] \| .["mem.util.used"]]` (502 entries) | 10.1 ms | **286 µs** | **35×** | 12.08 MB → **21.7 KB** |

With full-document strict validation (`applyStrict(bytes, TRUST_UNIQUE)`), the
same queries run in **4.7–5.5 ms** scalar and **1.4–1.7 ms** with `jjq-vector`
(6–7× over eager strict parse + apply).

### 4.4 Record Deserialization (`jjq-mapper` vs Jackson 3, Temurin 25.0.4)

| Record type | jjq generated (pre-parsed) | jjq reflection | Jackson 3 | Gen vs Jackson |
|---|---:|---:|---:|---:|
| simple (5 fields) | **6 ns** | 39 ns | 223 ns | **34.9×** |
| nested (record in record) | **14 ns** | 53 ns | 368 ns | **26.6×** |

End-to-end deserialization from `byte[]`:

| Record type | jjq (`fromBytes`, T27) | jjq (`fromBytes`, T25 baseline) | Jackson 3 (`fromBytes`, T25) | jjq speedup |
|---|---:|---:|---:|---:|
| `ids` (generated) | **80.3 ns** | — | — | — |
| `simple` | **140.8 ns** | 158 ns | 363 ns | **2.3–2.6×** |
| `nested` | **187.9 ns** | 205 ns | 468 ns | **2.3–2.5×** |
| `list` | **493.7 ns** | 477 ns | 954 ns | **2.0×** |

### 4.5 Jakarta JSON-B 3.0 Provider (`jjq-jsonb` vs Eclipse Yasson 3 & Jackson 3)

Standalone JMH (`JsonbProviderBenchmark`, `-prof gc`, JDK 25.0.4, `0.3.1` / `b72e3ecb`)
comparing `JjqJsonb` (no codegen, full JSON-B 3.0 spec compliance), `JqMapper`
(reflective Jackson bridge), `@JqMapped` generated (`jjq_gen`), Jackson 3.2.3,
and Eclipse Yasson 3.0.x across a 6-field POJO (`Payload` with `double`, `String`,
`int`, `boolean`, `List<String>`), an integer-only twin (`PayloadInt`), and a
50-element `List<Payload>` (ns/op and B/op, lower is better):

| Workload | `jjq-jsonb` | `jjq-mapper` (refl.) | `jjq` (`@JqMapped`) | Jackson 3 | Eclipse Yasson 3 | `jjq-jsonb` vs Jackson 3 / Yasson |
|---|---:|---:|---:|---:|---:|---|
| Single `Payload` — UTF-8 bytes/stream **write** | **191.8 ns** / **24 B** | 171.1 ns / 176 B | 107.5 ns / 152 B | 239.3 ns / 768 B | 449.1 ns / 1,928 B | **1.25×** / **2.34×** *(32× / 80× less alloc)* |
| Single `Payload` — UTF-8 bytes/stream **read** | **239.9 ns** / **728 B** | 289.7 ns / 576 B | 219.2 ns / 512 B | 351.5 ns / 1,232 B | 1,214.2 ns / 10,392 B | **1.47×** / **5.06×** *(1.7× / 14× less alloc)* |
| Single `Payload` — `String` **write** | **212.6 ns** / **200 B** | 204.9 ns / 200 B | — | 244.2 ns / 816 B | 353.8 ns / 1,280 B | **1.15×** / **1.66×** *(4.1× / 6.4× less alloc)* |
| Single `Payload` — `String` **read** | **242.2 ns** / **728 B** | 294.4 ns / 728 B | — | 485.2 ns / 1,136 B | 747.3 ns / 1,992 B | **2.00×** / **3.09×** *(1.6× / 2.7× less alloc)* |
| Single `PayloadInt` — UTF-8 bytes **write** | **149.2 ns** / **0 B** | 135.8 ns / 152 B | — | — | — | *zero-alloc stream write* |
| Single `PayloadInt` — UTF-8 bytes **read** | **238.5 ns** / **704 B** | 278.4 ns / 552 B | — | — | — | *matches `ReflectionDirectRead`* |
| 50-element `List<Payload>` — bytes/stream **write** | **9,634 ns** / **1.2 KB** | 9,515 ns / 8.2 KB | 6,105 ns / 7.0 KB | 10,169 ns / 19.0 KB | 17,574 ns / 29.8 KB | **1.06×** / **1.82×** *(16× / 25× less alloc)* |
| 50-element `List<Payload>` — bytes/stream **read** | **11,417 ns** / **30.8 KB** | 12,736 ns / 23.8 KB | 9,949 ns / 20.6 KB | 15,127 ns / 22.7 KB | 32,982 ns / 93.2 KB | **1.32×** / **2.89×** *(3.0× less alloc vs Yasson)* |

---

## 5. How to Replicate These Results

### Prerequisites

- Linux x86-64 (or aarch64) with `podman` (or `docker`), `git`, `maven`, `yq`,
  `jbang`, and `mise`
- JDK 25 or JDK 27 (Temurin recommended; JDK 27 required for `jjq-vector`)
- For async-profiler CPU profiling without root:
  `sudo sysctl kernel.perf_event_paranoid=1 kernel.kptr_restrict=0`

### 5.1 Replicate the Quarkus 4 Super Heroes A/B

#### Step 1 — Install `jjq` snapshots into `~/.m2`

```bash
git clone https://github.com/Hyperfoil/jjq.git
cd jjq
mvn -q install -DskipTests \
  -pl jjq-core,jjq-mapper,jjq-mapper-processor,jjq-mapper-jackson,jjq-jakarta,jjq-quarkus/runtime,jjq-quarkus/deployment -am
```

#### Step 2 — Clone `superheroes-automation` on the A/B branch

```bash
git clone -b jjq-quarkus4-ab https://github.com/stalep/superheroes-automation.git
cd superheroes-automation
```

This branch adds two state-only build modes on top of `modes/unified.build.script.yaml`:
- `modes/jackson.temurin27.build.script.yaml` — builds `rest-heroes` from
  `stalep/quarkus-super-heroes` branch `jjq-ab-jackson` (Quarkus 4 + Jackson 3)
- `modes/jjq.temurin27.build.script.yaml` — builds `rest-heroes` from
  `stalep/quarkus-super-heroes` branch `jjq-ab-jjq` (Quarkus 4 + `jjq-quarkus`)

Both branches seed `MockHeroService` with the 100 real heroes (`rest-heroes-100.tsv`,
~81 KB responses) and disable `DEBUG` logging.

#### Step 3 — Run the fixed-rate A/B (10,000 req/s, 60 s steady, JFR profiling)

Pick two dedicated physical cores for `HEROES_REST_CPU` (avoid CPU 0 and check
`cat /sys/devices/system/cpu/cpu6/topology/thread_siblings_list` so the cores
are not SMT siblings of each other). Replace `podman` with `docker` if using
Docker.

```bash
COMMON_OPTS="-S CONTAINER_RUNTIME=podman \
  -S APP_PROF_ENABLED=true -S ASPROF_VERSION=4.6 -S ASPROF_FORMAT=jfr \
  -S 'ASPROF_PARAMS=-i 1ms' \
  -S 'CONTAINER_RUNTIME_PARAMS=-v /tmp/async-profiler:/tmp/async-profiler:rw,Z -v /tmp/async-profiler-output:/tmp/async-profiler-output:rw,Z' \
  -S HEROES_REST_CPU=6,7 \
  -S PIDSTAT_ENABLED=false -S VMSTAT_ENABLED=false -S MPSTAT_ENABLED=false -S PERFSTAT_ENABLED=false \
  -S 'JAVA_OPTS_APPEND=-Dquarkus.http.host=0.0.0.0 -Djava.util.logging.manager=org.jboss.logmanager.LogManager -Xms1g -Xmx1g' \
  -S MVN_BUILD_ARGS=-Dheroes.mock-db=true"

# 1) Jackson 3 baseline (fixed 10k req/s, 60s steady)
./run.sh jackson.temurin27.build get-all-heroes hyperfoil local \
  "$COMMON_OPTS -S 'HF_BENCHMARK_PARAMS=-PUSERS_PER_SEC=10000 -PMAX_SESSIONS=8000 -PSHARED_CONNECTIONS=512 -PDRIVER_THREADS=8 -PWARMUP_DURATION=12s -PDURATION=60s'"

# 2) jjq-quarkus (fixed 10k req/s, 60s steady)
./run.sh jjq.temurin27.build get-all-heroes hyperfoil local \
  "$COMMON_OPTS -S 'HF_BENCHMARK_PARAMS=-PUSERS_PER_SEC=10000 -PMAX_SESSIONS=8000 -PSHARED_CONNECTIONS=512 -PDRIVER_THREADS=8 -PWARMUP_DURATION=12s -PDURATION=60s'"
```

#### Step 4 — Run the max-throughput A/B (closed-loop, 64 concurrent users, 60 s)

```bash
# 1) Jackson 3 max throughput
./run.sh jackson.temurin27.build get-all-heroes-max hyperfoil local \
  "$COMMON_OPTS -S 'HF_BENCHMARK_PARAMS=-PCONCURRENT_USERS=64 -PSHARED_CONNECTIONS=512 -PDRIVER_THREADS=8 -PWARMUP_DURATION=12s -PDURATION=60s'"

# 2) jjq-quarkus max throughput
./run.sh jjq.temurin27.build get-all-heroes-max hyperfoil local \
  "$COMMON_OPTS -S 'HF_BENCHMARK_PARAMS=-PCONCURRENT_USERS=64 -PSHARED_CONNECTIONS=512 -PDRIVER_THREADS=8 -PWARMUP_DURATION=12s -PDURATION=60s'"
```

#### Step 5 — Inspect reports and generate differential flamegraphs

Each run writes its Hyperfoil HTML report, `all.json`, container logs, and
steady-phase JFR under `report-output/<YYYYMMDD_HHMMSS>/`:

- `driver/get-all-heroes[-max]-report.html` — latency percentiles, throughput,
  errors, blocked time
- `sut/HEROES_asprof_steady.jfr` — 1 ms CPU profile of the steady phase

Verify that fixed-rate runs show **0 errors, 0 timeouts, 0 blocked time** and
matching request counts before comparing JFRs. Then generate normalized
differential flamegraphs in **both directions** using `jfrconv` (from
async-profiler 4.6):

```bash
JACKSON_JFR=report-output/<jackson_run>/sut/HEROES_asprof_steady.jfr
JJQ_JFR=report-output/<jjq_run>/sut/HEROES_asprof_steady.jfr

# Blue = CPU saved by jjq (drawn on jjq's stack tree)
jfrconv --norm --diff --title "Jackson 3 -> jjq [blue=saved]" \
  "$JACKSON_JFR" "$JJQ_JFR" diff-jackson-to-jjq.html

# Red/yellow = Jackson overhead (drawn on Jackson's stack tree)
jfrconv --norm --diff --title "jjq -> Jackson 3 [red=Jackson overhead]" \
  "$JJQ_JFR" "$JACKSON_JFR" diff-jjq-to-jackson.html

# Total normalized CPU sample counts
jfrconv --norm -o collapsed "$JACKSON_JFR" jackson.collapsed
jfrconv --norm -o collapsed "$JJQ_JFR" jjq.collapsed
awk '{s+=$NF} END {print "jackson samples:", s}' jackson.collapsed
awk '{s+=$NF} END {print "jjq samples:    ", s}' jjq.collapsed
```

> **Note on AMD Zen 4/5 systems:** if `cat /sys/devices/system/cpu/amd_pstate/prefcore`
> reports `enabled` and you observe uneven load across your pinned SUT cores,
> you can disable AMD preferred-core ranking (ITMT) at boot with
> `sudo grubby --update-kernel=ALL --args="amd_prefcore=disable"` and reboot.
> You can also run `mpstat -P 6,7 1 5` during the steady phase to confirm both
> SUT cores are balanced and observe network softirq overhead.

---

### 5.2 Replicate the JMH Parser, Query & Mapper Benchmarks

Build the shaded JMH benchmark jar from the `jjq` repo root:

```bash
mvn -q package -Pbenchmark -DskipTests \
  -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-mapper-processor,jjq-benchmark
```

Run individual benchmark suites (pinning to a quiet core with `taskset -c 6`
reduces variance):

```bash
JAR=jjq-benchmark/target/jjq-benchmark-0.2.5-SNAPSHOT.jar

# 1) JSON parsing & serialization vs Jackson 3
taskset -c 6 java -jar "$JAR" "JsonParseComparisonBenchmark|JsonSerializeComparisonBenchmark" \
  -f 3 -wi 5 -i 5 -prof gc

# 2) Record/POJO mapping & rest-heroes serialization (small objects + 81 KB real list)
taskset -c 6 java -jar "$JAR" \
  "JqMapperBenchmark.ser_(simple|nested|nestedPojo|collections|enums|order)_jjq_generated_bytes|JqMapperBenchmark.ser_(simple|nested|nestedPojo)_jackson_bytes|JqMapperBenchmark.ser_heroList(Real)?_jjq_arrayFast" \
  -f 3 -wi 5 -i 5 -prof gc

# 3) String escaping across lengths and clean/polluted charAt profiles
taskset -c 6 java -jar "$JAR" "JqEscapeBenchmark.ser_jjq_writeJsonString_batch" \
  -p stringLength=5,16,32,100 -p escapePercentage=0,1 -p script=ascii -p profileMode=clean,mixed \
  -f 3 -wi 5 -i 5 -prof gc

# 3b) Zero-alloc 512-bit jjq-vector escaping & hero-list (JDK 27+)
mvn -q package -DskipTests -pl jjq-vector
VEC_JAR=jjq-vector/target/jjq-vector-0.2.5-SNAPSHOT.jar
taskset -c 6 java -cp "$VEC_JAR:$JAR" org.openjdk.jmh.Main \
  "JqMapperBenchmark.ser_heroList(Real)?_jjq_arrayFast$" \
  -f 3 -wi 5 -i 5 -prof gc -jvmArgsAppend "--add-modules jdk.incubator.vector"
taskset -c 6 java -cp "$VEC_JAR:$JAR" org.openjdk.jmh.Main \
  "JqEscapeBenchmark.ser_jjq_escapeJsonToBytes_firstUse$" \
  -p stringLength=16,64,100,512,2048,8192,16384 -p escapePercentage=0,1,10 -p script=ascii -p escapePosition=random \
  -f 3 -wi 4 -i 4 -prof gc -jvmArgsAppend "--add-modules jdk.incubator.vector"

# 4) Production 14 MB queries & on-demand apply(byte[]) (requires 14 MB corpus)
taskset -c 6 java -jar "$JAR" "JjqProductionQueryBenchmark" \
  -f 3 -wi 5 -i 5 -prof gc

# 5) Jakarta JSON-B 3.0 provider vs Eclipse Yasson 3 & Jackson 3
taskset -c 6 java -jar "$JAR" "JsonbProviderBenchmark" \
  -f 3 -wi 5 -i 5 -prof gc
```

#### Optional: enable `jjq-vector` (JDK 27+ Vector API)

```bash
mvn -q package -pl jjq-vector -DskipTests
taskset -c 6 java --add-modules jdk.incubator.vector \
  -cp "$JAR:jjq-vector/target/jjq-vector-0.2.5-SNAPSHOT.jar" org.openjdk.jmh.Main \
  "JqMapperBenchmark.ser_heroList(Real)?_jjq_arrayFast" \
  -jvmArgsAppend "--add-modules jdk.incubator.vector" \
  -f 3 -wi 5 -i 5 -prof gc
```

> **Note:** After packaging `jjq-benchmark`, Maven Shade rewrites
> `jjq-benchmark/dependency-reduced-pom.xml`; run
> `git checkout -- jjq-benchmark/dependency-reduced-pom.xml` if you don't want
> it dirtying your working tree.
